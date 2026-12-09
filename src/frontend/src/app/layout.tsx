import type {Metadata} from 'next';
import type {ReactNode} from 'react';
import './globals.css';
import {SessionProvider} from '@/components/auth';
import {Shell} from '@/components/shell';
import {cookies} from 'next/headers';
import {LocaleProvider} from '@/components/locale';
export const metadata:Metadata={title:{default:'MEDORA · Hôm nay',template:'%s · MEDORA'},description:'Không gian làm việc quản lý phòng khám và hồ sơ bệnh án điện tử MEDORA.',robots:{index:false,follow:false}};
export default async function RootLayout({children}:{children:ReactNode}) {
  const preferred = (await cookies()).get('medora_locale')?.value;
  const locale = preferred === 'en' ? 'en' : 'vi';
  return <html lang={locale}><body><LocaleProvider initialLocale={locale}><SessionProvider><Shell>{children}</Shell></SessionProvider></LocaleProvider></body></html>;
}
