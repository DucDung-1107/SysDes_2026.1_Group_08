'use client';

import {createContext, useContext, useEffect, useRef, useState} from 'react';
import {flushSync} from 'react-dom';
import {usePathname} from 'next/navigation';
import type {FormEvent, ReactNode} from 'react';
import {HeartPulse, LockKeyhole, ArrowRight, ShieldCheck} from 'lucide-react';
import {ApiError, getCsrf, publicError, request, resetCsrf} from '@/lib/api';
import {allowed, configureFacilityZone} from '@/lib/contracts';
import {refreshReadContext, replaceContext, requestContext} from '@/lib/session-context';
import {draftLifetimeMs, restorable, safeDraftIntent, safeDraftValues} from '@/lib/draft';
import type {ActiveDraft, Quarantine} from '@/lib/draft';
import {LanguageSwitch, useLocale} from './locale';
import {Button, Loading, Notice} from './ui';

type FacilitySummary = {id:string; code:string; name:string; enabled:boolean};
type User = {
  id:string; username:string; displayName:string; facilityIds:string[]; facilities?:FacilitySummary[];
  facilityZone:string; idleTimeoutSeconds:number;
};
type Session = {user:User; facility:string; permissions:string[]};
type AuthValue = Session & {
  changeFacility:(id:string) => Promise<void>; logout:() => Promise<void>;
  registerDraft:(capture:(() => ActiveDraft|null)|null) => void;
  restoredDraft:ActiveDraft|null; consumeDraft:() => void;
  sessionNotice:ReactNode;
};
const Context = createContext<AuthValue|null>(null);

export function useSession() {
  const value = useContext(Context);
  if (!value) throw new Error('No session');
  return value;
}
export function facilityName(id:string, choices:FacilitySummary[] = []) {
  const facility = choices.find(choice => choice.id === id);
  return facility ? `${facility.name} · ${facility.code}` : 'Cơ sở được phân công';
}
async function bootstrap(preferred = '', check:() => void = () => undefined, previous?:Session):Promise<Session> {
  const user = await request<User>('/api/auth/me');
  check();
  const choices = (user.facilities ?? []).filter(choice => choice.enabled && user.facilityIds.includes(choice.id));
  const facility = choices.some(choice => choice.id === preferred) ? preferred : choices[0]?.id ?? '';
  // Do not install another actor's context while the previous actor's children are mounted.
  if (previous && (user.id !== previous.user.id || facility !== previous.facility)) {
    throw new ApiError(409,'CONTEXT_MISMATCH');
  }
  const context = requestContext();
  if (context.actor !== user.id || context.facility !== facility) replaceContext(user.id, facility);
  const permissions = facility
    ? await request<string[]>(`/api/auth/permissions?facilityId=${encodeURIComponent(facility)}`) : [];
  check();
  return {user, facility, permissions:[...permissions].sort()};
}
function canRestoreDraft(saved:Quarantine|null, active:Session|null):boolean {
  return Boolean(active && restorable(saved,active.user.id,active.facility)
    && allowed(active.permissions,saved?.draft.action.permission,saved?.draft.action.allPermissions));
}

export function SessionProvider({children}:{children:ReactNode}) {
  const {locale, t} = useLocale();
  const [state, setState] = useState<Session|null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<unknown>(null);
  const [reason, setReason] = useState<'expired'|'changed'|'access'|null>(null);
  const [offer, setOffer] = useState(false);
  const [restoredDraft, setRestoredDraft] = useState<ActiveDraft|null>(null);
  const [restoring, setRestoring] = useState(false);
  const [transitioning, setTransitioning] = useState(false);
  const [protectedHidden, setProtectedHidden] = useState(false);
  const session = useRef<Session|null>(null);
  const quarantine = useRef<Quarantine|null>(null);
  const capture = useRef<(() => ActiveDraft|null)|null>(null);
  const lastContact = useRef(0);
  const protectedRoot = useRef<HTMLDivElement>(null);
  const channel = useRef<BroadcastChannel|null>(null);
  const validating = useRef(false);
  const generation = useRef(0);
  const transition = useRef(false);
  const hiddenFocus = useRef<HTMLElement|null>(null);

  function checkGeneration(expected:number) {
    if (generation.current !== expected) throw new DOMException('Session changed','AbortError');
  }

  function clearDraft() {
    quarantine.current = null;
    capture.current = null;
    setRestoredDraft(null);
    setOffer(false);
  }
  function install(next:Session) {
    configureFacilityZone(next.user.facilityZone);
    if (quarantine.current && !canRestoreDraft(quarantine.current,next)) clearDraft();
    session.current = next;
    lastContact.current = Date.now();
    setState(next);
    setReason(null);
    setError(null);
    setOffer(canRestoreDraft(quarantine.current,next));
    const visible = document.visibilityState === 'visible';
    setProtectedHidden(!visible);
    if (protectedRoot.current) protectedRoot.current.hidden = !visible;
    if (visible) {
      if (hiddenFocus.current?.isConnected) hiddenFocus.current.focus({preventScroll:true});
      hiddenFocus.current = null;
    }
  }
  function hideProtected() {
    setProtectedHidden(true);
    const root = protectedRoot.current;
    if (!root) return;
    if (root.contains(document.activeElement)) hiddenFocus.current = document.activeElement as HTMLElement;
    root.hidden = true;
  }
  function invalidate(kind:'expired'|'context'|'access', preserve = kind === 'expired') {
    if (kind === 'expired' && !session.current) return;
    generation.current += 1;
    const previous = session.current;
    // Capture synchronously, before protected children unmount. Repeated 401s do not extend TTL.
    if (preserve && previous && !quarantine.current) {
      const draft = capture.current?.();
      if (draft?.dirty) quarantine.current = {actor:previous.user.id, facility:previous.facility,
        expiresAt:Date.now() + draftLifetimeMs, draft:{...draft,
          values:safeDraftValues(draft.action.fields ?? [],draft.values),
          intent:safeDraftIntent(draft.action.fields ?? [],draft.intent)}};
    }
    if (!preserve) clearDraft();
    if (protectedRoot.current) protectedRoot.current.hidden = true;
    capture.current = null;
    hiddenFocus.current = null;
    session.current = null;
    replaceContext();
    resetCsrf();
    setState(null);
    setRestoredDraft(null);
    setOffer(false);
    setReason(kind === 'expired' ? 'expired' : kind === 'access' ? 'access' : 'changed');
  }
  async function validateVisible() {
    if (validating.current || transition.current) return;
    validating.current = true;
    const previous = session.current;
    hideProtected();
    const expected = ++generation.current;
    try {
      const next = await bootstrap(previous?.facility, () => checkGeneration(expected), previous ?? undefined);
      if (previous && next.permissions.join('|') !== previous.permissions.join('|')) {
        clearDraft();
        replaceContext(next.user.id,next.facility);
      } else {
        // Permission codes alone cannot detect withdrawal of a clinical assignment.
        const draft = capture.current?.();
        if (draft?.refreshRecord) await draft.refreshRecord();
        checkGeneration(expected);
      }
      flushSync(() => {
        refreshReadContext();
        install(next);
      });
    } catch (failure) {
      if (failure instanceof Error && failure.name === 'AbortError') return;
      if (failure instanceof ApiError && failure.status === 401) invalidate('expired');
      else if (failure instanceof ApiError && failure.status === 403) invalidate('access',false);
      else if (failure instanceof ApiError && failure.code === 'CONTEXT_MISMATCH') invalidate('context',false);
      else {
        // A failed identity check hides the workspace but retains a same-identity draft in RAM.
        invalidate('expired');
        setError(failure);
      }
    } finally {
      validating.current = false;
    }
  }

  useEffect(() => {
    let mounted = true;
    const expected = ++generation.current;
    bootstrap('', () => {if (!mounted) throw new DOMException('Unmounted','AbortError'); checkGeneration(expected);})
      .then(next => {if (mounted) install(next);})
      .catch(failure => {if (mounted && !(failure instanceof ApiError && failure.status === 401)) setError(failure);})
      .finally(() => {if (mounted) setLoading(false);});
    const loss = (event:Event) => invalidate((event as CustomEvent<'expired'|'context'|'access'>).detail);
    const contact = () => {lastContact.current = Date.now();};
    const visibility = () => {
      if (document.visibilityState === 'visible') void validateVisible();
      else hideProtected();
    };
    const pagehide = () => {
      // Flush the unmount before a page can enter BFCache; no draft survives a hidden page snapshot.
      // Logout already erased the workspace; do not abort its keepalive revocation request.
      if (!transition.current) flushSync(() => invalidate('context', false));
    };
    const pageshow = (event:PageTransitionEvent) => {if (event.persisted) void validateVisible();};
    const external = () => invalidate('context', false);
    const storage = (event:StorageEvent) => {if (event.key === 'medora:invalidate') external();};
    if (typeof BroadcastChannel !== 'undefined') {
      channel.current = new BroadcastChannel('medora-session');
      channel.current.onmessage = external; // Advisory invalidation only; never accept an identity from a message.
    }
    const timer = setInterval(() => {
      if (quarantine.current && Date.now() >= quarantine.current.expiresAt) clearDraft();
      const active = session.current;
      if (active && active.user.idleTimeoutSeconds > 0
        && Date.now() - lastContact.current >= active.user.idleTimeoutSeconds * 1000) invalidate('expired');
    },1000);
    window.addEventListener('medora:identity-loss', loss);
    window.addEventListener('medora:contact', contact);
    window.addEventListener('pagehide', pagehide);
    window.addEventListener('pageshow', pageshow);
    window.addEventListener('storage', storage);
    document.addEventListener('visibilitychange', visibility);
    return () => {
      mounted = false;
      clearInterval(timer);
      channel.current?.close();
      window.removeEventListener('medora:identity-loss', loss);
      window.removeEventListener('medora:contact', contact);
      window.removeEventListener('pagehide', pagehide);
      window.removeEventListener('pageshow', pageshow);
      window.removeEventListener('storage', storage);
      document.removeEventListener('visibilitychange', visibility);
    };
    // Event handlers read refs so invalidation always captures the current form synchronously.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  },[]);

  function broadcast() {
    try {channel.current?.postMessage({invalidate:true});} catch { /* A closing channel is advisory only. */ }
    try {
      localStorage.setItem('medora:invalidate', crypto.randomUUID());
      localStorage.removeItem('medora:invalidate');
    } catch { /* Storage can be disabled; server context assertions remain authoritative. */ }
  }
  async function login(username:string, password:string) {
    if (transition.current) return;
    transition.current = true;
    setTransitioning(true);
    setError(null);
    try {
      const expected = ++generation.current;
      replaceContext();
      resetCsrf();
      await getCsrf();
      try {
        await request('/api/auth/login', {method:'POST', headers:{'Content-Type':'application/x-www-form-urlencoded'},
          body:new URLSearchParams({username,password})});
      } finally {
        // Even a lost login response may have changed the shared session cookie.
        broadcast();
      }
      checkGeneration(expected);
      resetCsrf();
      install(await bootstrap(quarantine.current?.facility, () => checkGeneration(expected)));
    } finally {
      transition.current = false;
      setTransitioning(false);
    }
  }
  async function changeFacility(facility:string) {
    const previous = session.current;
    if (transition.current || !previous?.user.facilities?.some(choice => choice.id === facility && choice.enabled)
      || facility === previous.facility) return;
    transition.current = true;
    setTransitioning(true);
    invalidate('context', false);
    const expected = ++generation.current;
    try {install(await bootstrap(facility, () => checkGeneration(expected)));} catch (failure) {setError(failure);}
    finally {transition.current = false; setTransitioning(false);}
  }
  async function logout() {
    if (transition.current) return;
    transition.current = true;
    setTransitioning(true);
    flushSync(() => invalidate('context',false));
    setReason(null);
    broadcast();
    try {await request('/api/auth/logout',{method:'POST',keepalive:true});}
    catch (failure) {setError(failure);}
    finally {transition.current = false; setTransitioning(false);}
  }
  async function restore() {
    const saved = quarantine.current;
    const active = session.current;
    const expected = generation.current;
    if (!canRestoreDraft(saved,active)) {clearDraft(); return;}
    setRestoring(true);
    try {
      const draft = saved!.draft;
      const latest = draft.refreshRecord ? await draft.refreshRecord() : draft.latest;
      if (generation.current !== expected || session.current !== active || quarantine.current !== saved
        || !canRestoreDraft(saved,session.current)) return;
      quarantine.current = null;
      setOffer(false);
      setError(null);
      setRestoredDraft({...draft, latest});
    } catch (failure) {
      if (quarantine.current === saved) setError(failure);
    } finally {setRestoring(false);}
  }
  if (loading) return <div className="session-loading"><HeartPulse size={32} aria-hidden="true"/><Loading/></div>;
  if (!state) return <Login onLogin={login} error={error} reason={reason} blocked={transitioning}/>;
  if (!state.facility) return <div className="no-facility"><LanguageSwitch/><h1>{t('auth.noFacility')}</h1>
    <p>{t('auth.noFacilityHint')}</p><Button onClick={() => void logout()}>{t('auth.logout')}</Button></div>;
  const sessionNotice = <>
    {offer ? <Notice>{t('auth.restoreHint')}<div className="action-bar">
        <Button onClick={() => void restore()} busy={restoring}>{t('auth.restore')}</Button>
        <Button onClick={clearDraft} disabled={restoring}>{t('auth.forget')}</Button>
      </div></Notice> : null}
    {error ? <Notice kind="error">{publicError(error,locale)}</Notice> : null}
  </>;
  return <Context.Provider value={{...state, changeFacility, logout, restoredDraft, sessionNotice,
    registerDraft:supplier => {capture.current = supplier;}, consumeDraft:() => setRestoredDraft(null)}}>
    <div ref={protectedRoot} hidden={protectedHidden}
      key={JSON.stringify([state.user.id,state.facility,state.permissions])}>{children}</div>
  </Context.Provider>;
}
function Login({onLogin,error:initialError,reason,blocked}:{onLogin:(username:string,password:string) => Promise<void>;
  error:unknown; reason:'expired'|'changed'|'access'|null; blocked:boolean}) {
  const {locale,t} = useLocale();
  const pathname = usePathname();
  const auditDenied = reason === 'access' && (pathname === '/workspace/audit' || pathname === '/workspace/patient-audit');
  const [error,setError] = useState<unknown>(initialError);
  const [busy,setBusy] = useState(false);
  async function submit(event:FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    setBusy(true);
    setError(null);
    try {await onLogin(String(data.get('username')),String(data.get('password')));}
    catch (failure) {setError(failure);}
    finally {setBusy(false);}
  }
  return <main className="login"><section className="login-story">
    <div className="login-brand"><HeartPulse size={31} aria-hidden="true"/><span>medora</span></div>
    <div className="login-intro"><p className="login-kicker">{t('auth.workspace')}</p>
      <h1>{t('auth.headline')}</h1><p>{t('auth.story')}</p></div>
    <div className="login-foot"><ShieldCheck size={18} aria-hidden="true"/>{t('auth.scope')}</div>
  </section><section className="login-form-panel"><LanguageSwitch/><div className="login-form">
    <span className="icon-tile"><LockKeyhole size={24} aria-hidden="true"/></span>
    <h2>{t('auth.welcome')}</h2><p className="muted">{t('auth.subtitle')}</p>
    <form onSubmit={submit}>
      {reason ? <Notice>{t(reason === 'expired' ? 'auth.expired' : auditDenied ? 'audit.forbidden' : reason === 'access' ? 'error.forbidden' : 'auth.changed')}</Notice> : null}
      {error || initialError ? <Notice kind="error">{publicError(error || initialError,locale)}</Notice> : null}
      <label className="field">{t('auth.username')}<input name="username" placeholder="staff.demo"
        autoComplete="username" required spellCheck={false} autoCapitalize="none" maxLength={64}/></label>
      <label className="field">{t('auth.password')}<input name="password" type="password"
        placeholder="••••••••••••" autoComplete="current-password" required/></label>
      <Button type="submit" variant="primary" busy={busy} disabled={blocked}>{t('auth.login')}<ArrowRight size={17} aria-hidden="true"/></Button>
    </form><p className="login-help">{t('auth.help')}</p>
  </div><small className="login-copyright">MEDORA · Clinic workspace & EMR</small></section></main>;
}
