'use client';

import {createContext, useContext, useEffect, useState} from 'react';
import type {ReactNode} from 'react';
import {legacyMessage, message} from '@/lib/messages';
import type {Locale, MessageKey} from '@/lib/messages';

const Context = createContext<{
  locale:Locale; setLocale:(locale:Locale) => void;
}>({locale:'vi', setLocale:() => undefined});

export function LocaleProvider({initialLocale, children}:{initialLocale:Locale; children:ReactNode}) {
  const [locale, setLocale] = useState(initialLocale);
  useEffect(() => {
    document.documentElement.lang = locale;
    document.cookie = `medora_locale=${locale}; Path=/; Max-Age=31536000; SameSite=Lax`;
  }, [locale]);
  return <Context.Provider value={{locale, setLocale}}>{children}</Context.Provider>;
}

export function useLocale() {
  const context = useContext(Context);
  return {...context,
    t:(key:MessageKey, values?:Record<string,string|number>) => message(context.locale, key, values),
    text:(source:string) => legacyMessage(context.locale, source).text,
  };
}

export function Text({children}:{children:string}) {
  const {locale} = useLocale();
  const result = legacyMessage(locale, children);
  return <span lang={result.lang} data-translation-fallback={result.missing || undefined}>{result.text}</span>;
}

export function LanguageSwitch() {
  const {locale, setLocale, t} = useLocale();
  return <label className="language-switch">{t('common.language')}
    <select value={locale} onChange={event => setLocale(event.target.value === 'en' ? 'en' : 'vi')}>
      <option value="vi" lang="vi">Tiếng Việt</option><option value="en" lang="en">English</option>
    </select>
  </label>;
}
