'use client';
import {Button,Notice} from '@/components/ui';
import {useLocale} from '@/components/locale';
export default function ErrorPage({reset}:{reset:()=>void}) {
  const {t}=useLocale();
  return <section><h1>{t('error.server')}</h1><Notice kind="error">{t('error.generic')}</Notice><Button onClick={reset}>{t('common.retry')}</Button></section>;
}
