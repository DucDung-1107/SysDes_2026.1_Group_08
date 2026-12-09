export type RequestContext = {actor:string; facility:string; epoch:number};

let current:RequestContext = {actor:'', facility:'', epoch:0};
const pending = new Set<AbortController>();
let readRevision = 0;
const readListeners = new Set<() => void>();

export function readContextRevision():number {
  return readRevision;
}
export function subscribeReadContext(listener:() => void):() => void {
  readListeners.add(listener);
  return () => {readListeners.delete(listener);};
}
// Refresh authorized reads without aborting a possibly committed mutation.
export function refreshReadContext():void {
  readRevision += 1;
  for (const listener of readListeners) listener();
}

export function requestContext():RequestContext {
  return {...current};
}

export function replaceContext(actor = '', facility = ''):RequestContext {
  for (const controller of pending) controller.abort();
  pending.clear();
  current = {actor, facility, epoch:current.epoch + 1};
  refreshReadContext();
  return requestContext();
}

export function assertCurrent(context:RequestContext):void {
  if (context.epoch !== current.epoch) {
    throw new DOMException('The session context changed.', 'AbortError');
  }
}

export function trackRequest(controller:AbortController):() => void {
  pending.add(controller);
  return () => pending.delete(controller);
}

export function signalIdentityLoss(reason:'expired'|'context'|'access'):void {
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent('medora:identity-loss', {detail:reason}));
  }
}
