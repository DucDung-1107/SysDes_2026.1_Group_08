import {test} from 'node:test';
import assert from 'node:assert/strict';
import {mutationIntent} from '../src/lib/contracts.ts';

test('a bodyless invoice retry stays bound to its original encounter', () => {
  const path='/api/facilities/clinic/encounters/first/invoices';
  const intent=mutationIntent('POST',path,undefined);
  assert.equal(mutationIntent('post',path,undefined),intent);
  assert.notEqual(mutationIntent('POST','/api/facilities/clinic/encounters/second/invoices',undefined),intent);
});

test('changing the method, facility or payment body starts a different intent', () => {
  const path='/api/facilities/first/invoices/invoice/payments';
  const body=JSON.stringify({amount:50000,method:'CASH'});
  const intent=mutationIntent('POST',path,body);
  assert.notEqual(mutationIntent('PUT',path,body),intent);
  assert.notEqual(mutationIntent('POST',path.replace('/first/','/second/'),body),intent);
  assert.notEqual(mutationIntent('POST',path,JSON.stringify({amount:60000,method:'CASH'})),intent);
});
