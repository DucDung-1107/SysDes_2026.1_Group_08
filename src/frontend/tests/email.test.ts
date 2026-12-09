import {test} from 'node:test';
import assert from 'node:assert/strict';
import {ApiError, request, resetCsrf} from '../src/lib/api.ts';
import {validateFields} from '../src/lib/contracts.ts';
import type {FieldSpec} from '../src/lib/schema.ts';

const email: FieldSpec = {name:'email',label:'Email công việc',type:'email',maxLength:254};

test('work email is optional and malformed nonempty values are rejected before submission', () => {
  assert.deepEqual(validateFields([email],{}),{});
  assert.deepEqual(validateFields([email],{email:'  '}),{});
  assert.deepEqual(validateFields([email],{email:' Person@EXAMPLE.COM '}),{});
  for (const value of ['invalid','two@@example.com','space in@example.com','name@']) {
    assert.ok(validateFields([email],{email:value}).email);
  }
});

test('a duplicate email retains HTTP status and safe field feedback without retrying', async () => {
  const original=globalThis.fetch;
  let calls=0;
  globalThis.fetch=async () => {
    calls++;
    return new Response(JSON.stringify({error:'EMAIL_ALREADY_EXISTS',fieldErrors:{email:'EMAIL_ALREADY_EXISTS'}}),
      {status:409,headers:{'Content-Type':'application/json'}});
  };
  try {
    await assert.rejects(request('/email-test'),error => {
      assert.ok(error instanceof ApiError);
      assert.equal(error.status,409);
      assert.equal(error.fieldErrors.email,'EMAIL_ALREADY_EXISTS');
      assert.doesNotMatch(error.message,/EMAIL_ALREADY_EXISTS/);
      return true;
    });
    assert.equal(calls,1);
  } finally {globalThis.fetch=original;resetCsrf();}
});

test('unknown field error codes never expose raw server text to the operator', () => {
  const error=new ApiError(400,'UNEXPECTED_DATABASE_DETAIL',{email:'SQL_DETAIL_WITH_PRIVATE_DATA'});
  assert.doesNotMatch(error.message,/UNEXPECTED_DATABASE_DETAIL/);
  assert.doesNotMatch(error.fieldErrors.email,/SQL_DETAIL/);
});
