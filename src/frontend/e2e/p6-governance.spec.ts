import {test,expect,request,type APIRequestContext,type Page,type Locator} from '@playwright/test';
import {readFileSync} from 'node:fs';

const fixture=JSON.parse(readFileSync(process.env.MEDORA_BROWSER_FIXTURE!,'utf8'));
const prefix=`/api/facilities/${fixture.facilityId}`;
const newKey=()=>`governance-browser-${crypto.randomUUID()}`;

async function actor(name:string) {
  const api=await request.newContext({baseURL:fixture.apiOrigin});
  const csrf=await (await api.get('/api/auth/csrf')).json();
  expect((await api.post('/api/auth/login',{form:{username:`qa.${name}`,password:fixture.password},
    headers:{[csrf.headerName]:csrf.token}})).status()).toBe(204);
  return api;
}
async function call(api:APIRequestContext,name:string,method:string,path:string,data?:unknown,key?:string) {
  const csrf=await (await api.get('/api/auth/csrf')).json();
  return api.fetch(prefix+path,{method,data,headers:{[csrf.headerName]:csrf.token,
    'X-Medora-Actor':fixture.actors[name],'X-Medora-Facility':fixture.facilityId,
    ...(key?{'Idempotency-Key':key}:{})}});
}
async function patient(name:string) {
  const api=await actor('reception');
  try {
    const response=await call(api,'reception','POST','/patients',{
      fullName:`${name} ${Date.now()} ${crypto.randomUUID().slice(0,6)}`,dateOfBirth:'2000-01-02',sex:'UNKNOWN'});
    expect(response.status()).toBe(201);return response.json();
  } finally {await api.dispose();}
}
async function login(page:Page,name:string) {
  await page.goto('/');
  const username=page.getByLabel('Tên đăng nhập',{exact:true});
  const logout=page.getByRole('button',{name:/^(Đăng xuất|Sign out)$/});
  await expect(username.or(logout)).toBeVisible();
  if(await logout.isVisible())await logout.click();
  await expect(username).toBeVisible();
  await username.fill(`qa.${name}`);
  await page.getByLabel('Mật khẩu',{exact:true}).fill(fixture.password);
  await page.getByRole('button',{name:'Đăng nhập',exact:true}).click();
  await expect(page.getByRole('button',{name:'Đăng xuất',exact:true})).toBeVisible();
}
async function choose(select:Locator,label:string) {
  const option=select.locator('option').filter({hasText:label});
  await expect(option).toHaveCount(1);
  await select.selectOption((await option.getAttribute('value'))!);
}
async function confirm(page:Page) {
  const checkbox=page.getByRole('dialog').locator('.confirmation input');
  if(await checkbox.count())await checkbox.check();
}
async function finish(page:Page,label:string) {
  await confirm(page);
  const dialog=page.getByRole('dialog');
  await dialog.getByRole('button',{name:label,exact:true}).click();
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toBeVisible();
  await dialog.getByRole('button',{name:'Đóng',exact:true}).click();
}
async function pendingMerge(source:string,target:string) {
  const api=await actor('reception');
  try {
    const response=await call(api,'reception','POST','/merge-requests',{sourceId:source,targetId:target,reason:'Synthetic browser verification'},newKey());
    expect(response.status()).toBe(200);return response.json();
  } finally {await api.dispose();}
}
async function readyVisit(name:string) {
  const person=await patient(name);
  const reception=await actor('reception'),doctor=await actor('doctor'),nurse=await actor('nurse'),manager=await actor('manager');
  try {
    const policy=await (await call(manager,'manager','GET','/clinic-policy')).json();
    expect((await call(manager,'manager','PUT','/clinic-policy',{
      version:policy.version,autoRefundLimit:0,dischargeApprovalRequired:true})).status()).toBe(200);
    const response=await call(reception,'reception','POST','/check-ins',{
      patientId:person.id,doctorId:fixture.actors.doctor,nurseId:fixture.actors.nurse,identityVerified:true});
    expect(response.status()).toBe(201);const encounter=await response.json();
    expect((await call(doctor,'doctor','POST',`/encounters/${encounter.id}/start`,{version:0})).status()).toBe(200);
    expect((await call(doctor,'doctor','POST',`/encounters/${encounter.id}/diagnoses`,{code:'DEMO-001',symptoms:'Synthetic'})).status()).toBe(201);
    const note=await (await call(doctor,'doctor','POST',`/encounters/${encounter.id}/notes`,{
      subjective:'Synthetic',objective:'Synthetic',assessment:'Synthetic',plan:'Synthetic'})).json();
    expect((await call(doctor,'doctor','POST',`/encounters/${encounter.id}/notes/${note.id}/sign`,{version:0})).status()).toBe(200);
    expect((await call(nurse,'nurse','POST',`/encounters/${encounter.id}/vitals`,{
      pulseBpm:80,measuredAt:new Date(Date.now()-1000).toISOString(),verified:true})).status()).toBe(201);
    return {person,encounter};
  } finally {await Promise.all([reception.dispose(),doctor.dispose(),nurse.dispose(),manager.dispose()]);}
}
async function requestDischarge(page:Page,id:string,reason:string) {
  await page.goto(`/workspace/encounters?id=${id}`);
  await page.getByRole('button',{name:'Gửi yêu cầu duyệt ra về',exact:true}).click();
  await page.getByRole('dialog').getByRole('textbox',{name:/Lý do đề nghị ra về/}).fill(reason);
  const response=page.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith(`/encounters/${id}/discharge-requests`));
  await finish(page,'Gửi yêu cầu duyệt ra về');
  const saved=await response;expect(saved.status()).toBe(200);return saved.json();
}
async function dischargeDecision(page:Page,id:string,action:string) {
  await page.goto(`/workspace/discharge-approvals?id=${id}`);
  await page.getByRole('button',{name:'Ghi quyết định ra về',exact:true}).click();
  const dialog=page.getByRole('dialog');
  await dialog.getByRole('combobox',{name:/Quyết định/}).selectOption(action);
  await dialog.getByRole('textbox',{name:/^Lý do/}).fill('Synthetic independent browser decision');
  await finish(page,'Ghi quyết định ra về');
}

test('P6B named merge lookup, identity error and registrar approval in VI/EN',async ({page},info)=>{
  test.setTimeout(90000);
  const source=await patient('P6B named source'),target=await patient('P6B named target');
  await login(page,'reception');await page.goto('/workspace/merges');
  await page.getByRole('button',{name:'Tạo yêu cầu hợp nhất',exact:true}).click();
  let dialog=page.getByRole('dialog');
  const search=page.waitForResponse(r=>r.url().endsWith('/patients/search')&&r.request().postDataJSON()?.q===source.fullName);
  await dialog.locator('input[type=search]').nth(0).fill(source.fullName);
  await choose(dialog.getByRole('combobox',{name:/Hồ sơ nguồn/}),source.fullName);
  const lookup=await search;expect(lookup.request().method()).toBe('POST');expect(lookup.url()).not.toContain(encodeURIComponent(source.fullName));
  await dialog.locator('input[type=search]').nth(1).fill(target.fullName);
  await choose(dialog.getByRole('combobox',{name:/Hồ sơ giữ lại/}),target.fullName);
  await dialog.getByRole('textbox',{name:/^Lý do/}).fill('Synthetic distinct browser records');
  const created=page.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith('/merge-requests'));
  await finish(page,'Tạo yêu cầu hợp nhất');const pending=await (await created).json();
  await page.goto(`/workspace/merges?id=${pending.id}`);
  await expect(page.getByRole('button',{name:'Xác minh và quyết định',exact:true})).toHaveCount(0);
  await login(page,'registrar');await page.goto(`/workspace/merges?id=${pending.id}`);
  await expect(page.locator('.detail-panel')).toContainText(source.fullName);
  await expect(page.locator('.detail-panel')).toContainText(source.code);
  await page.getByRole('button',{name:'Xác minh và quyết định',exact:true}).click();dialog=page.getByRole('dialog');
  await expect(dialog).toContainText(source.fullName);
  await expect(dialog).toContainText(target.code);
  await dialog.getByRole('combobox',{name:/Quyết định/}).selectOption('APPROVE');
  await dialog.getByRole('textbox',{name:/^Lý do/}).fill('Synthetic identity review');
  await confirm(page);
  const invalid=page.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith(`/merge-requests/${pending.id}/decision`));
  await dialog.getByRole('button',{name:'Xác minh và quyết định',exact:true}).click();
  expect((await invalid).status()).toBe(422);
  const identity=dialog.getByRole('checkbox',{name:/Đã xác minh hai hồ sơ/});
  await expect(identity).toHaveAttribute('aria-invalid','true');
  await info.attach('P6B-identity-verification-field422',{body:await dialog.screenshot(),contentType:'image/png'});
  await identity.check();await finish(page,'Xác minh và quyết định');
  await expect(page.locator('.detail-panel')).toContainText('Hoàn tất');
  await info.attach('P6B-named-merge-completed',{body:await page.locator('.detail-panel').screenshot(),contentType:'image/png'});
  await page.getByRole('combobox',{name:'Ngôn ngữ',exact:true}).selectOption('en');
  await expect(page.locator('.detail-panel')).toContainText('Completed');
  await info.attach('P6B-merge-english',{body:await page.locator('.detail-panel').screenshot(),contentType:'image/png'});
});

test('P6B stale merge decision preserves draft and refresh disables terminal action',async ({page},info)=>{
  test.setTimeout(90000);
  const source=await patient('P6B stale source'),target=await patient('P6B stale target');
  const pending=await pendingMerge(source.id,target.id);
  await login(page,'registrar');await page.goto(`/workspace/merges?id=${pending.id}`);
  await page.getByRole('button',{name:'Xác minh và quyết định',exact:true}).click();
  const dialog=page.getByRole('dialog');
  await dialog.getByRole('combobox',{name:/Quyết định/}).selectOption('REJECT');
  const reason=dialog.getByRole('textbox',{name:/^Lý do/});await reason.fill('Synthetic preserved draft');
  const registrar=await actor('registrar');
  try {expect((await call(registrar,'registrar','POST',`/merge-requests/${pending.id}/decision`,{
    version:0,action:'REJECT',identityVerified:false,reason:'Synthetic concurrent decision'},newKey())).status()).toBe(200);}
  finally {await registrar.dispose();}
  await confirm(page);
  const rejected=page.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith(`/merge-requests/${pending.id}/decision`));
  await dialog.getByRole('button',{name:'Xác minh và quyết định',exact:true}).click();expect((await rejected).status()).toBe(409);
  await expect(reason).toHaveValue('Synthetic preserved draft');
  await dialog.getByRole('button',{name:'Tải bản mới, giữ nội dung đang nhập',exact:true}).click();
  await expect(reason).toHaveValue('Synthetic preserved draft');
  await expect(dialog.getByRole('button',{name:'Xác minh và quyết định',exact:true})).toBeDisabled();
  await info.attach('P6B-real409-preserves-draft-terminal-rebase',{body:await dialog.screenshot(),contentType:'image/png'});
});

test('P6B latest discharge request supersedes old approval and rejection keeps closure blocked',async ({page},info)=>{
  test.setTimeout(120000);
  const data=await readyVisit('P6B discharge cycles');
  const doctor=await actor('doctor');
  try {
    await login(page,'doctor');const first=await requestDischarge(page,data.encounter.id,'Synthetic first approval request');
    await page.goto('/workspace/discharge-approvals');
    await expect(page.getByRole('heading',{name:'Bạn chưa có quyền truy cập',exact:true})).toBeVisible();
    await expect(page.locator('.detail-panel')).toHaveCount(0);
    await login(page,'manager');await dischargeDecision(page,first.id,'APPROVE');
    let current=await (await call(doctor,'doctor','GET',`/encounters/${data.encounter.id}`)).json();
    expect((await call(doctor,'doctor','POST',`/encounters/${data.encounter.id}/submit-for-closure`,{version:current.version})).status()).toBe(200);
    await login(page,'doctor');const second=await requestDischarge(page,data.encounter.id,'Synthetic new approval cycle');
    expect(second.requestSequence).toBe(2);
    expect((await (await call(doctor,'doctor','GET',`/encounters/${data.encounter.id}/closure-checklist`)).json()).canComplete).toBe(false);
    await login(page,'manager');await dischargeDecision(page,second.id,'REJECT');
    expect((await (await call(doctor,'doctor','GET',`/encounters/${data.encounter.id}/closure-checklist`)).json()).canComplete).toBe(false);
    await page.goto(`/workspace/discharge-approvals?id=${first.id}`);
    await expect(page.getByRole('button',{name:'Ghi quyết định ra về',exact:true})).toHaveCount(0);
    await expect(page.locator('.detail-panel')).toContainText('Yêu cầu hiện tại');
    await info.attach('P6B-old-approval-retained-without-current-authority',{body:await page.locator('.detail-panel').screenshot(),contentType:'image/png'});
    await login(page,'doctor');const third=await requestDischarge(page,data.encounter.id,'Synthetic corrected approval request');
    await login(page,'manager');await dischargeDecision(page,third.id,'APPROVE');
    await info.attach('P6B-current-discharge-independent-approval',{body:await page.locator('.detail-panel').screenshot(),contentType:'image/png'});
    expect((await (await call(doctor,'doctor','GET',`/encounters/${data.encounter.id}/closure-checklist`)).json()).canComplete).toBe(true);
    current=await (await call(doctor,'doctor','GET',`/encounters/${data.encounter.id}`)).json();
    expect((await call(doctor,'doctor','POST',`/encounters/${data.encounter.id}/complete`,{
      version:current.version,summary:'Synthetic completed',instructions:'Synthetic',followUp:'Synthetic'})).status()).toBe(200);
  } finally {await doctor.dispose();}
});

test('P6B lost discharge reply recovers historical intent without restoring superseded authority',async ({page},info)=>{
  test.setTimeout(90000);
  const data=await readyVisit('P6B lost reply');
  await login(page,'doctor');await page.goto(`/workspace/encounters?id=${data.encounter.id}`);
  let committed='';let writes=0;
  // Real first commit; only its browser transport response is deliberately lost.
  await page.route(`**${prefix}/encounters/${data.encounter.id}/discharge-requests`,async route=>{
    writes++;const response=await route.fetch();expect(response.status()).toBe(200);
    committed=(await response.json()).id;await route.abort('failed');
  });
  await page.getByRole('button',{name:'Gửi yêu cầu duyệt ra về',exact:true}).click();
  const dialog=page.getByRole('dialog');
  await dialog.getByRole('textbox',{name:/Lý do đề nghị ra về/}).fill('Synthetic unknown original request');
  await confirm(page);await dialog.getByRole('button',{name:'Gửi yêu cầu duyệt ra về',exact:true}).click();
  const check=dialog.getByRole('button',{name:'Kiểm tra trạng thái đã ghi nhận (chỉ đọc)',exact:true});
  await expect(check).toBeVisible();expect(committed).not.toBe('');
  const doctor=await actor('doctor');let latest='';
  try {
    const second=await call(doctor,'doctor','POST',`/encounters/${data.encounter.id}/discharge-requests`,{reason:'Synthetic newer cycle from another session'},newKey());
    expect(second.status()).toBe(200);latest=(await second.json()).id;
  } finally {await doctor.dispose();}
  await check.click();await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toBeVisible();
  await info.attach('P6B-recorded-old-intent-after-new-cycle',{body:await dialog.screenshot(),contentType:'image/png'});
  await dialog.getByRole('button',{name:'Đóng',exact:true}).click();expect(writes).toBe(1);
  await login(page,'manager');await page.goto(`/workspace/discharge-approvals?id=${committed}`);
  await expect(page.getByRole('button',{name:'Ghi quyết định ra về',exact:true})).toHaveCount(0);
  await page.goto(`/workspace/discharge-approvals?id=${latest}`);
  await expect(page.getByRole('button',{name:'Ghi quyết định ra về',exact:true})).toBeVisible();
});
