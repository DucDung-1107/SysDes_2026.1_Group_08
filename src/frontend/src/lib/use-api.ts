'use client';

import {useEffect, useState, useSyncExternalStore} from 'react';
import {ApiError, publicError, request} from './api';
import {readContextRevision, requestContext, subscribeReadContext} from './session-context';
import {useLocale} from '@/components/locale';

export function useApi(path:string|null, revision = 0, searchBody?:string) {
  const {locale} = useLocale();
  const epoch = requestContext().epoch;
  const readRevision = useSyncExternalStore(subscribeReadContext,readContextRevision,() => 0);
  const key = path ? JSON.stringify([path, revision, searchBody ?? null, epoch, readRevision]) : '';
  const [state,setState] = useState<{key:string; data:unknown; error:unknown}>({key:'',data:undefined,error:null});
  useEffect(() => {
    if (!path) return;
    const controller = new AbortController();
    const options = searchBody === undefined ? {signal:controller.signal}
      : {signal:controller.signal, method:'POST', body:searchBody};
    request(path,options).then(data => {
      if (!controller.signal.aborted) setState({key,data,error:null});
    }).catch(error => {
      if (!controller.signal.aborted && !(error instanceof Error && error.name === 'AbortError')) {
        setState({key,data:undefined,error});
      }
    });
    return () => controller.abort();
  },[path,key,searchBody]);
  return {
    data:state.key === key ? state.data : undefined,
    error:state.key === key && state.error ? publicError(state.error,locale) : '',
    errorStatus:state.key === key && state.error instanceof ApiError ? state.error.status : undefined,
    errorCode:state.key === key && state.error instanceof ApiError ? state.error.code : undefined,
    loading:Boolean(path) && state.key !== key,
  };
}
