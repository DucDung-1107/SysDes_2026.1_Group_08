import {test,expect,request,type APIRequestContext,type Page,type Locator} from '@playwright/test';
import {readFileSync} from 'node:fs';

const fixture=JSON.parse(readFileSync(process.env.MEDORA_BROWSER_FIXTURE!,'utf8'));
const prefix=`/api/facilities/${fixture.facilityId}`;
let sequence=0;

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
async function setPolicy(limit:number) {
  const api=await actor('manager');
  try {
    const current=await (await call(api,'manager','GET','/clinic-policy')).json();
    expect((await call(api,'manager','PUT','/clinic-policy',{
      version:current.version,autoRefundLimit:limit,dischargeApprovalRequired:false})).status()).toBe(200);
  } finally {await api.dispose();}
}
async function completedVisit(title:string,billable=true) {
  const admin=await actor('admin'),reception=await actor('reception'),doctor=await actor('doctor');
  const nurse=await actor('nurse'),manager=await actor('manager');
  try {
    await setPolicy(0);
    const name=`${title} ${Date.now()} ${++sequence}`;
    const serviceResponse=await call(admin,'admin','POST','/services',{
      code:`FIN_${Date.now()}_${sequence}`,name:`Synthetic service ${sequence}`,durationMinutes:20,bufferMinutes:0,enabled:true});
    expect(serviceResponse.status()).toBe(201);const service=await serviceResponse.json();
    expect((await call(admin,'admin','POST','/provider-services',{providerId:fixture.actors.doctor,serviceId:service.id})).status()).toBe(204);
    expect((await call(manager,'manager','POST','/service-prices',{serviceId:service.id,amount:100000,currency:'VND',
      effectiveFrom:new Date(Date.now()-86400000).toISOString()})).status()).toBe(200);
    const created=await call(reception,'reception','POST','/patients',{fullName:name,dateOfBirth:'2000-01-02',sex:'UNKNOWN'});
    expect(created.status()).toBe(201);const patient=await created.json();
    const checked=await call(reception,'reception','POST','/check-ins',{
      patientId:patient.id,doctorId:fixture.actors.doctor,nurseId:fixture.actors.nurse,identityVerified:true});
    expect(checked.status()).toBe(201);let encounter=await checked.json();
    const started=await call(doctor,'doctor','POST',`/encounters/${encounter.id}/start`,{version:encounter.version});
    expect(started.status()).toBe(200);encounter=await started.json();
    if(billable)expect((await call(doctor,'doctor','PUT',`/encounters/${encounter.id}/consultation-service`,{
      serviceId:service.id,version:encounter.version})).status()).toBe(200);
    const base=`/encounters/${encounter.id}`;
    expect((await call(doctor,'doctor','POST',`${base}/diagnoses`,{code:'DEMO-001',symptoms:'Synthetic'})).status()).toBe(201);
    expect((await call(nurse,'nurse','POST',`${base}/vitals`,{
      pulseBpm:80,measuredAt:new Date(Date.now()-1000).toISOString(),verified:true})).status()).toBe(201);
    const noteResponse=await call(doctor,'doctor','POST',`${base}/notes`,{
      subjective:'Synthetic',objective:'Synthetic',assessment:'Synthetic',plan:'Synthetic'});
    expect(noteResponse.status()).toBe(201);const note=await noteResponse.json();
    expect((await call(doctor,'doctor','POST',`${base}/notes/${note.id}/sign`,{version:note.version})).status()).toBe(200);
    const current=await (await call(doctor,'doctor','GET',base)).json();
    const waiting=await call(doctor,'doctor','POST',`${base}/submit-for-closure`,{version:current.version});
    expect(waiting.status()).toBe(200);
    expect((await call(doctor,'doctor','POST',`${base}/complete`,{version:(await waiting.json()).version,
      summary:'Synthetic closure',instructions:'Synthetic',followUp:'Synthetic'})).status()).toBe(200);
    return {patient,encounter,service};
  } finally {await Promise.all([admin,reception,doctor,nurse,manager].map(api=>api.dispose()));}
}
async function financialFixture(title:string,amount=100000,limit=0) {
  const visit=await completedVisit(title),cashier=await actor('cashier');
  try {
    const created=await call(cashier,'cashier','POST',`/encounters/${visit.encounter.id}/invoice`,undefined,`create-${Date.now()}`);
    expect(created.status()).toBe(200);let invoice=await created.json();
    const issued=await call(cashier,'cashier','POST',`/invoices/${invoice.id}/issue`,{version:invoice.version});
    expect(issued.status()).toBe(200);invoice=await issued.json();
    const paid=await call(cashier,'cashier','POST',`/invoices/${invoice.id}/payments`,{
      amount,currency:'VND',method:'CASH',receivedVerified:true},`pay-${Date.now()}`);
    expect(paid.status()).toBe(200);const payment=await paid.json();
    if(limit)await setPolicy(limit);
    return {...visit,invoice,payment};
  } finally {await cashier.dispose();}
}
async function login(page:Page,name:string) {
  await page.goto('/');
  const logout=page.getByRole('button',{name:'Đăng xuất',exact:true});
  const username=page.getByLabel('Tên đăng nhập',{exact:true});
  await expect(username.or(logout)).toBeVisible();
  if(await logout.isVisible()) {
    const loggedOut=page.waitForResponse(response=>response.url().endsWith('/api/auth/logout'));
    await logout.click();await loggedOut;
    await expect(username).toBeVisible();
  }
  await username.fill(`qa.${name}`);
  await page.getByLabel('Mật khẩu',{exact:true}).fill(fixture.password);
  await page.getByRole('button',{name:'Đăng nhập',exact:true}).click();
  await expect(page.getByRole('button',{name:'Đăng xuất',exact:true})).toBeVisible();
}
async function choose(select:Locator,text:string) {
  const option=select.locator('option').filter({hasText:text});await expect(option).toHaveCount(1);
  await select.selectOption((await option.getAttribute('value'))!);
}
async function confirm(page:Page) {
  const checkbox=page.getByRole('dialog').locator('.confirmation input');
  if(await checkbox.count())await checkbox.check();
}
async function finish(page:Page,label:string) {
  await confirm(page);
  const dialog=page.getByRole('dialog');await dialog.getByRole('button',{name:label,exact:true}).click();
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toBeVisible();
  await dialog.getByRole('button',{name:'Đóng',exact:true}).click();
}
async function requestRefund(page:Page,amount:number) {
  await page.getByRole('button',{name:'Yêu cầu hoàn tiền',exact:true}).click();
  const dialog=page.getByRole('dialog');
  await expect(dialog.getByRole('spinbutton',{name:/Số tiền đề nghị hoàn/})).toHaveValue('');
  await dialog.getByRole('spinbutton',{name:/Số tiền đề nghị hoàn/}).fill(String(amount));
  await dialog.getByRole('textbox',{name:/^Lý do/}).fill('Synthetic browser refund');
  const saved=page.waitForResponse(response=>response.request().method()==='POST'&&response.url().endsWith(`${prefix}/refunds`));
  await finish(page,'Yêu cầu hoàn tiền');const response=await saved;expect(response.status()).toBe(200);
  return response.json();
}

test('P6A named invoice, field-bound overpayment, receipt JSON and full payment in VI/EN',async ({page},info)=>{
  test.setTimeout(120000);await page.setViewportSize({width:1920,height:1080});
  const data=await completedVisit('P6A cashier');await login(page,'cashier');await page.goto('/workspace/invoices');
  await page.getByRole('button',{name:'Lập hóa đơn từ lượt khám',exact:true}).click();
  let dialog=page.getByRole('dialog');
  const lookup=page.waitForResponse(response=>response.url().endsWith('/invoice-contexts/search')&&response.request().postDataJSON()?.q===data.patient.fullName);
  await dialog.locator('input[type=search]').fill(data.patient.fullName);
  await choose(dialog.getByRole('combobox',{name:/Lượt khám đã kết thúc/}),data.patient.fullName);
  const searched=await lookup;expect(searched.request().method()).toBe('POST');expect(searched.url()).not.toContain(encodeURIComponent(data.patient.fullName));
  const created=page.waitForResponse(response=>response.request().method()==='POST'&&response.url().endsWith(`/encounters/${data.encounter.id}/invoice`));
  await finish(page,'Lập hóa đơn từ lượt khám');const invoice=await (await created).json();
  await login(page,'finance');await page.goto(`/workspace/invoices?id=${invoice.id}`);
  await expect(page.locator('.detail-panel')).toContainText(data.patient.fullName);
  await page.getByRole('button',{name:'Áp dụng giảm giá',exact:true}).click();dialog=page.getByRole('dialog');
  await dialog.getByRole('spinbutton',{name:/Số tiền giảm/}).fill('10000');
  await dialog.getByRole('textbox',{name:/^Lý do/}).fill('Synthetic authorized discount');await finish(page,'Áp dụng giảm giá');
  await login(page,'cashier');await page.goto(`/workspace/invoices?id=${invoice.id}`);
  await finishAfterOpen(page,'Phát hành hóa đơn');
  await expect(page.locator('.detail-panel')).toContainText('Hóa đơn đã phát hành, không thể sửa.');
  await expect(page.getByRole('button',{name:'Áp dụng giảm giá',exact:true})).toHaveCount(0);
  await page.getByRole('button',{name:'Ghi nhận thanh toán',exact:true}).click();dialog=page.getByRole('dialog');
  await dialog.getByRole('spinbutton',{name:/Số tiền đã nhận/}).fill('90001');
  await dialog.getByRole('combobox',{name:/Phương thức/}).selectOption('CASH');
  await dialog.getByRole('checkbox',{name:/Tôi đã xác minh cơ sở nhận đủ/}).check();await confirm(page);
  const rejected=page.waitForResponse(response=>response.request().method()==='POST'&&response.url().endsWith(`/invoices/${invoice.id}/payments`));
  await dialog.getByRole('button',{name:'Ghi nhận thanh toán',exact:true}).click();expect((await rejected).status()).toBe(409);
  await expect(dialog.getByRole('spinbutton',{name:/Số tiền đã nhận/})).toHaveAttribute('aria-invalid','true');
  await info.attach('P6A-real-overpayment409',{body:await dialog.screenshot(),contentType:'image/png'});
  await dialog.getByRole('button',{name:'Tải bản mới, giữ nội dung đang nhập',exact:true}).click();
  await expect(dialog.locator('.reconciliation')).toContainText('Còn phải thu');
  await dialog.getByRole('spinbutton',{name:/Số tiền đã nhận/}).fill('40000');
  await dialog.locator('.reconciliation input[type=checkbox]').check();
  const recorded=page.waitForResponse(response=>response.request().method()==='POST'&&response.url().endsWith(`/invoices/${invoice.id}/payments`));
  await finish(page,'Ghi nhận thanh toán');const payment=await (await recorded).json();expect(payment.invoice.status).toBe('PARTIALLY_PAID');
  await page.goto(`/workspace/receipts?id=${payment.id}`);await page.getByRole('button',{name:'Tải biên nhận',exact:true}).click();
  const downloading=page.waitForEvent('download');await finish(page,'Tải biên nhận');const download=await downloading;
  expect(download.suggestedFilename()).toBe(`${payment.code}.json`);const receipt=JSON.parse(readFileSync((await download.path())!,'utf8'));
  expect(receipt.id).toBe(payment.id);expect(receipt.amount).toBe('40000');
  await page.goto(`/workspace/invoices?id=${invoice.id}`);await page.getByRole('button',{name:'Ghi nhận thanh toán',exact:true}).click();dialog=page.getByRole('dialog');
  await dialog.getByRole('spinbutton',{name:/Số tiền đã nhận/}).fill('50000');
  await dialog.getByRole('combobox',{name:/Phương thức/}).selectOption('BANK_TRANSFER');
  await dialog.getByRole('checkbox',{name:/Tôi đã xác minh cơ sở nhận đủ/}).check();await finish(page,'Ghi nhận thanh toán');
  await expect(page.getByRole('button',{name:'Ghi nhận thanh toán',exact:true})).toHaveCount(0);
  await page.locator('.view-section').filter({has:page.getByRole('heading',{name:'Các khoản đã thu',exact:true})})
    .getByRole('button',{name:'Xem thông tin',exact:true}).click();
  await expect(page.locator('.detail-panel')).toContainText(payment.code);
  await info.attach('P6A-paid-invoice-named',{body:await page.locator('.detail-panel').screenshot(),contentType:'image/png'});
  await page.getByRole('combobox',{name:'Ngôn ngữ',exact:true}).selectOption('en');
  await expect(page.getByRole('heading',{name:'Invoices',exact:true})).toBeVisible();
  await expect(page.locator('.detail-panel')).toContainText(data.patient.fullName);
  await expect(page.locator('[data-translation-fallback=true]')).toHaveCount(0);
  await info.attach('P6A-English-invoice',{body:await page.screenshot(),contentType:'image/png'});
});

async function finishAfterOpen(page:Page,label:string) {
  await page.getByRole('button',{name:label,exact:true}).click();await finish(page,label);
}

test('QA46 ineligible invoice retains the encounter and shows private-safe context, list retry and denial',async({page},info)=>{
  test.setTimeout(120000);
  const data=await completedVisit('QA46 no billable service',false);
  await login(page,'cashier');await page.goto('/workspace/invoices');
  await page.getByRole('button',{name:'Lập hóa đơn từ lượt khám',exact:true}).click();
  const dialog=page.getByRole('dialog');
  await dialog.locator('input[type=search]').fill(data.patient.fullName);
  const selected=dialog.getByRole('combobox',{name:/Lượt khám đã kết thúc/});await choose(selected,data.patient.fullName);
  await confirm(page);
  const refused=page.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith(`/encounters/${data.encounter.id}/invoice`));
  await dialog.getByRole('button',{name:'Lập hóa đơn từ lượt khám',exact:true}).click();
  const response=await refused;expect(response.status()).toBe(409);expect((await response.json()).error).toBe('NO_ELIGIBLE_BILLABLE_ITEMS');
  await expect(dialog).toContainText('Chưa thể lập hóa đơn: lượt khám chưa hoàn tất hoặc chưa có dịch vụ tính phí.');
  await expect(selected).toHaveValue(data.encounter.id);
  await dialog.getByRole('button',{name:'Xem lượt khám',exact:true}).click();
  const context=dialog.getByRole('region',{name:'Xem lượt khám',exact:true});
  await expect(context).toContainText(data.patient.fullName);await expect(context).toContainText(data.patient.code);
  await expect(context).not.toContainText(/subjective|assessment|symptoms|storageKey/);
  await info.attach('QA46-real409-retained-encounter-context',{body:await dialog.screenshot(),contentType:'image/png'});
  page.once('dialog',prompt=>prompt.accept());await dialog.getByRole('button',{name:'Hủy',exact:true}).click();
  let unavailable=true;
  await page.route(`**${prefix}/invoices/search`,async route=>{
    if(unavailable){unavailable=false;await route.fulfill({status:503,contentType:'application/json',body:JSON.stringify({error:'SERVER_ERROR'})});}
    else await route.continue();
  });
  await page.goto('/workspace/invoices');await expect(page.getByRole('button',{name:'Thử lại',exact:true})).toBeVisible();
  await info.attach('QA46-injected-list503-retry',{body:await page.screenshot(),contentType:'image/png'});
  const recovered=page.waitForResponse(r=>r.url().endsWith('/invoices/search')&&r.status()===200);
  await page.getByRole('button',{name:'Thử lại',exact:true}).click();await recovered;
  await expect(page.getByRole('button',{name:'Thử lại',exact:true})).toHaveCount(0);
  await page.unroute(`**${prefix}/invoices/search`);
  await page.route(`**${prefix}/invoices/search`,route=>route.fulfill({status:403,contentType:'application/json',body:JSON.stringify({error:'FORBIDDEN'})}));
  await page.goto('/workspace/invoices');await expect(page.getByRole('table')).toHaveCount(0);
  await expect(page.getByText(/Bạn không có quyền/).first()).toBeVisible();
  await info.attach('QA46-injected-list403-cleared-data',{body:await page.screenshot(),contentType:'image/png'});
});

test('P6A cumulative refund and two-person approval retain named policy and execution history',async ({page},info)=>{
  test.setTimeout(120000);await page.setViewportSize({width:1920,height:1080});
  const data=await financialFixture('P6A cumulative',2000,1000);await login(page,'finance');await page.goto('/workspace/receipts');
  await page.getByRole('button',{name:'Bộ lọc',exact:true}).click();
  await page.getByRole('textbox',{name:/Tìm mã hoặc tên bệnh nhân/}).fill(data.patient.fullName);
  const search=page.waitForResponse(response=>response.url().endsWith('/payments/search')&&response.request().postDataJSON()?.q===data.patient.fullName);
  await page.getByRole('button',{name:'Áp dụng bộ lọc',exact:true}).click();expect((await search).request().method()).toBe('POST');
  const row=page.getByRole('row').filter({hasText:data.patient.fullName});await expect(row).toContainText(data.payment.code);
  await expect(row).not.toContainText(/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i);
  await page.goto(`/workspace/receipts?id=${data.payment.id}`);const first=await requestRefund(page,700);expect(first.status).toBe('COMPLETED');
  await page.goto(`/workspace/refunds?id=${first.id}`);await expect(page.locator('.detail-panel')).toContainText('Tự động theo chính sách');
  await page.locator('.view-section').filter({has:page.getByRole('heading',{name:'Lịch sử xử lý',exact:true})})
    .getByRole('button',{name:'Xem thông tin',exact:true}).click();
  await expect(page.locator('.detail-panel')).toContainText('limit=1000');
  await info.attach('P6A-automatic-policy-evidence',{body:await page.locator('.detail-panel').screenshot(),contentType:'image/png'});
  await page.goto(`/workspace/receipts?id=${data.payment.id}`);const pending=await requestRefund(page,700);expect(pending.status).toBe('PENDING_APPROVAL');expect(pending.invoice).toBeUndefined();
  await page.goto(`/workspace/refunds?id=${pending.id}`);await expect(page.getByRole('button',{name:'Duyệt yêu cầu hoàn',exact:true})).toHaveCount(0);
  await login(page,'reviewer');await page.goto(`/workspace/refunds?id=${pending.id}`);
  await page.getByRole('button',{name:'Duyệt yêu cầu hoàn',exact:true}).click();const dialog=page.getByRole('dialog');
  await dialog.getByRole('combobox',{name:/Quyết định/}).selectOption('APPROVE');
  await dialog.getByRole('textbox',{name:/^Lý do/}).fill('Synthetic independent approval');await finish(page,'Duyệt yêu cầu hoàn');
  // The approver may execute after a different requester; no third-person rule is invented.
  await finishAfterOpen(page,'Thực hiện hoàn tiền');
  await expect(page.getByRole('button',{name:'Thực hiện hoàn tiền',exact:true})).toHaveCount(0);
  await expect(page.locator('.detail-panel')).toContainText('Synthetic finance');
  await expect(page.locator('.detail-panel')).toContainText('Synthetic reviewer');
  await page.locator('.view-section').filter({has:page.getByRole('heading',{name:'Lịch sử xử lý',exact:true})})
    .getByRole('button',{name:'Xem thông tin',exact:true}).click();
  await info.attach('P6A-independent-approval-completed',{body:await page.locator('.detail-panel').screenshot(),contentType:'image/png'});
});

test('P6A stale refundable amount keeps input and rebases an unversioned payment safely',async ({page},info)=>{
  test.setTimeout(90000);const data=await financialFixture('P6A stale refund',1000);await login(page,'finance');
  await page.goto(`/workspace/receipts?id=${data.payment.id}`);await page.getByRole('button',{name:'Yêu cầu hoàn tiền',exact:true}).click();
  const dialog=page.getByRole('dialog'),amount=dialog.getByRole('spinbutton',{name:/Số tiền đề nghị hoàn/});
  await expect(amount).toHaveValue('');await amount.fill('700');await dialog.getByRole('textbox',{name:/^Lý do/}).fill('Synthetic retained draft');
  const other=await actor('reviewer');
  try {expect((await call(other,'reviewer','POST','/refunds',{paymentId:data.payment.id,amount:700,reason:'Synthetic competing reservation'},`competing-${Date.now()}`)).status()).toBe(200);}
  finally {await other.dispose();}
  await confirm(page);const failed=page.waitForResponse(response=>response.request().method()==='POST'&&response.url().endsWith(`${prefix}/refunds`));
  await dialog.getByRole('button',{name:'Yêu cầu hoàn tiền',exact:true}).click();expect((await failed).status()).toBe(409);
  await expect(amount).toHaveAttribute('aria-invalid','true');await expect(amount).toHaveValue('700');
  await dialog.getByRole('button',{name:'Tải bản mới, giữ nội dung đang nhập',exact:true}).click();
  await expect(dialog.locator('.reconciliation')).toContainText('Còn có thể hoàn');await expect(amount).toHaveValue('700');
  await info.attach('P6A-refund-rebase-real409',{body:await dialog.screenshot(),contentType:'image/png'});
  await amount.fill('300');await dialog.locator('.reconciliation input[type=checkbox]').check();
  const saved=page.waitForResponse(response=>response.request().method()==='POST'&&response.url().endsWith(`${prefix}/refunds`));
  await finish(page,'Yêu cầu hoàn tiền');expect((await saved).request().postDataJSON()).toEqual({paymentId:data.payment.id,amount:300,reason:'Synthetic retained draft'});
  await expect(page.getByRole('button',{name:'Yêu cầu hoàn tiền',exact:true})).toHaveCount(0);
});

test('P6A lost reply after a real refund commit reconciles the bound intent without another effect',async ({page},info)=>{
  test.setTimeout(90000);const data=await financialFixture('P6A uncertain');await login(page,'finance');
  await page.goto(`/workspace/receipts?id=${data.payment.id}`);let committed='',key='',sends=0;
  await page.route(`**${prefix}/refunds`,async route=>{
    sends++;key=route.request().headers()['idempotency-key'];
    const response=await route.fetch();expect(response.status()).toBe(200);committed=(await response.json()).id;
    // Transport fault injection AFTER the actual server transaction, not a mocked financial success.
    await route.abort('failed');
  });
  await page.getByRole('button',{name:'Yêu cầu hoàn tiền',exact:true}).click();const dialog=page.getByRole('dialog');
  await dialog.getByRole('spinbutton',{name:/Số tiền đề nghị hoàn/}).fill('1000');await dialog.getByRole('textbox',{name:/^Lý do/}).fill('Synthetic uncertain refund');
  await confirm(page);await dialog.getByRole('button',{name:'Yêu cầu hoàn tiền',exact:true}).click();
  const check=dialog.getByRole('button',{name:'Kiểm tra trạng thái đã ghi nhận (chỉ đọc)',exact:true});await expect(check).toBeVisible();
  expect(committed).toBeTruthy();expect(key).toBeTruthy();
  const status=page.waitForResponse(response=>response.url().endsWith(`/payments/${data.payment.id}/refund-requests/${key}`));
  await check.click();const result=await (await status).json();expect(result.status).toBe('RECORDED');expect(result.result.id).toBe(committed);
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toBeVisible();
  await info.attach('P6A-recorded-refund-after-lost-reply',{body:await dialog.screenshot(),contentType:'image/png'});
  await dialog.getByRole('button',{name:'Đóng',exact:true}).click();expect(sends).toBe(1);
  const finance=await actor('finance');
  try {const refunds=await (await call(finance,'finance','GET',`/invoices/${data.invoice.id}/refunds`)).json();expect(refunds.totalElements).toBe(1);expect(refunds.items[0].id).toBe(committed);}
  finally {await finance.dispose();}
});

test('P6A a rejected retry keeps the earlier unknown intent until its recorded result is verified',async ({page},info)=>{
  test.setTimeout(90000);
  const data=await financialFixture('P6A rejected retry',1000);
  await login(page,'finance');
  await page.goto(`/workspace/receipts?id=${data.payment.id}`);
  const attempts:{key:string;body:string|null}[]=[];
  let committed='';
  let checks=0;
  await page.route(`**${prefix}/refunds`,async route=>{
    attempts.push({key:route.request().headers()['idempotency-key'],body:route.request().postData()});
    if(attempts.length===1) {
      const response=await route.fetch();
      expect(response.status()).toBe(200);
      committed=(await response.json()).id;
      await route.abort('failed');
      return;
    }
    // Controlled current-attempt rejection; it cannot undo the actual earlier commit.
    await route.fulfill({status:409,contentType:'application/json',body:JSON.stringify({
      error:'REFUND_EXCEEDS_AVAILABLE_PAYMENT',recovery:'REFRESH',
      fieldErrors:{amount:'REFUND_EXCEEDS_AVAILABLE_PAYMENT'},
    })});
  });
  await page.route(`**${prefix}/payments/${data.payment.id}/refund-requests/*`,async route=>{
    // Deliberately stale status observation, not a claim about the real ledger.
    if(checks++===0) await route.fulfill({status:200,contentType:'application/json',body:JSON.stringify({status:'UNKNOWN'})});
    else await route.continue();
  });
  await page.getByRole('button',{name:'Yêu cầu hoàn tiền',exact:true}).click();
  const dialog=page.getByRole('dialog');
  const amount=dialog.getByRole('spinbutton',{name:/Số tiền đề nghị hoàn/});
  await amount.fill('700');
  await dialog.getByRole('textbox',{name:/^Lý do/}).fill('Synthetic original unknown intent');
  await confirm(page);
  await dialog.getByRole('button',{name:'Yêu cầu hoàn tiền',exact:true}).click();
  const check=dialog.getByRole('button',{name:'Kiểm tra trạng thái đã ghi nhận (chỉ đọc)',exact:true});
  await expect(check).toBeVisible();
  await check.click();
  await expect(dialog.getByRole('status').filter({hasText:'Chưa tìm thấy kết quả đã ghi nhận'})).toBeVisible();
  await dialog.getByRole('button',{name:'Gửi lại đúng yêu cầu cũ (có thể ghi dữ liệu)',exact:true}).click();
  await expect(dialog).toContainText('Lần gửi lại bị từ chối');
  await dialog.getByRole('button',{name:'Tải bản mới, giữ nội dung đang nhập',exact:true}).click();
  await expect(dialog.locator('.reconciliation')).toContainText('300');
  await expect(amount).toHaveValue('700');
  await expect(amount).toBeDisabled();
  await expect(dialog.locator('.uncertain-request')).toBeVisible();
  await expect(dialog.getByRole('button',{name:'Yêu cầu hoàn tiền',exact:true})).toHaveCount(0);
  await info.attach('P6A-rejected-retry-preserves-original-intent',{body:await dialog.screenshot(),contentType:'image/png'});
  await check.click();
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toBeVisible();
  expect(attempts).toHaveLength(2);
  expect(attempts[1]).toEqual(attempts[0]);
  const finance=await actor('finance');
  try {
    const refunds=await (await call(finance,'finance','GET',`/invoices/${data.invoice.id}/refunds`)).json();
    expect(refunds.totalElements).toBe(1);
    expect(refunds.items[0].id).toBe(committed);
  } finally {await finance.dispose();}
});
