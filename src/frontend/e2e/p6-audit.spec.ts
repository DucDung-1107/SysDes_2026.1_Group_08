import {test,expect,request,type Page} from '@playwright/test';
import {readFileSync} from 'node:fs';

const fixture=JSON.parse(readFileSync(process.env.MEDORA_BROWSER_FIXTURE!,'utf8'));
const prefix=`/api/facilities/${fixture.facilityId}`;

async function patient() {
  const api=await request.newContext({baseURL:fixture.apiOrigin});
  try {
    let csrf=await (await api.get('/api/auth/csrf')).json();
    expect((await api.post('/api/auth/login',{form:{username:'qa.reception',password:fixture.password},headers:{[csrf.headerName]:csrf.token}})).status()).toBe(204);
    csrf=await (await api.get('/api/auth/csrf')).json();
    const response=await api.post(prefix+'/patients',{data:{fullName:`Audit browser ${Date.now()} ${crypto.randomUUID().slice(0,8)}`,dateOfBirth:'2000-01-02',sex:'UNKNOWN'},
      headers:{[csrf.headerName]:csrf.token,'X-Medora-Actor':fixture.actors.reception,'X-Medora-Facility':fixture.facilityId}});
    expect(response.status()).toBe(201);return response.json();
  } finally {await api.dispose();}
}
async function login(page:Page,name='auditor') {
  await page.goto('/');await page.getByLabel('Tên đăng nhập',{exact:true}).fill(`qa.${name}`);
  await page.getByLabel('Mật khẩu',{exact:true}).fill(fixture.password);
  await page.getByRole('button',{name:'Đăng nhập',exact:true}).click();
  await expect(page.getByRole('button',{name:'Đăng xuất',exact:true})).toBeVisible();
}

test('P6D named optional filters, seven-day defaults and immutable audit detail',async({page},info)=>{
  const person=await patient();await login(page);
  const initial=page.waitForResponse(r=>r.url().endsWith('/audit-events/search'));
  await page.goto('/workspace/audit');const response=await initial;expect(response.status()).toBe(200);
  const period=response.request().postDataJSON();
  expect((Date.parse(period.to)-Date.parse(period.from))/86400000).toBe(7);
  const filters=page.getByRole('button',{name:'Bộ lọc',exact:true});await expect(filters).toHaveAttribute('aria-expanded','false');await filters.click();
  const required=page.locator('label[for="filter-audit-from"] .required-label');
  await expect(required).toHaveText('* Bắt buộc');
  expect(await required.evaluate(element=>getComputedStyle(element).color)).toBe('rgb(196, 61, 75)');
  await expect(page.locator('#filter-audit-from')).toHaveAttribute('required','');
  await expect(page.locator('#filter-audit-from')).not.toHaveValue('');
  await expect(page.locator('#filter-audit-to')).toHaveAttribute('required','');
  await expect(page.locator('#filter-audit-actor')).not.toHaveAttribute('required','');
  await expect(page.locator('label[for="filter-audit-actor"] .required-label')).toHaveCount(0);
  await page.getByRole('searchbox',{name:/Người thực hiện/}).fill('qa.reception');
  await page.locator('#filter-audit-actor').selectOption(fixture.actors.reception);
  await page.getByRole('searchbox',{name:/Đối tượng/}).fill(person.code);
  await page.locator('#filter-audit-target').selectOption(person.id);
  await page.getByRole('searchbox',{name:/Mã thao tác/}).fill('PATIENT_CREATED');
  await page.locator('#filter-audit-action').selectOption('PATIENT_CREATED');
  await page.getByRole('button',{name:'Áp dụng bộ lọc',exact:true}).click();
  const table=page.getByRole('table');await expect(table.getByText(person.fullName,{exact:true})).toBeVisible();
  expect(await table.innerText()).not.toMatch(/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i);
  await table.getByRole('button',{name:/^Chi tiết/}).click();
  await expect(page.getByRole('button',{name:'Đóng chi tiết',exact:true})).toBeVisible();
  await expect(page.getByRole('button',{name:/^(Sửa|Xóa)/})).toHaveCount(0);
  await page.screenshot({path:info.outputPath('audit-named-readonly.png'),fullPage:true});
});

test('P6D invalid required dates stay local and incompatible named filters show an empty state',async({page})=>{
  const person=await patient();await login(page);await page.goto('/workspace/audit');
  await page.getByRole('button',{name:'Bộ lọc',exact:true}).click();
  await page.locator('#filter-audit-from').fill('');
  let searches=0;page.on('request',r=>{if(r.url().endsWith('/audit-events/search'))searches++;});
  await page.getByRole('button',{name:'Áp dụng bộ lọc',exact:true}).click();
  await expect(page.locator('#filter-audit-from-error')).toBeVisible();expect(searches).toBe(0);
  await page.locator('#filter-audit-from').fill('20/12/2026 10:00');await page.locator('#filter-audit-to').fill('19/12/2026 10:00');
  await page.getByRole('button',{name:'Áp dụng bộ lọc',exact:true}).click();
  await expect(page.locator('#filter-audit-to-error')).toBeVisible();expect(searches).toBe(0);
  await page.getByRole('button',{name:'Đặt lại',exact:true}).click();
  await page.getByRole('button',{name:'Bộ lọc',exact:true}).click();
  await page.getByRole('searchbox',{name:/Người thực hiện/}).fill('qa.auditor');
  await page.locator('#filter-audit-actor').selectOption(fixture.actors.auditor);
  await page.getByRole('searchbox',{name:/Đối tượng/}).fill(person.code);
  await page.locator('#filter-audit-target').selectOption(person.id);
  await page.getByRole('button',{name:'Áp dụng bộ lọc',exact:true}).click();
  await expect(page.getByText('Chưa có dữ liệu',{exact:true})).toBeVisible();
});

test('P6D injected read503 recovers, real missing detail reports404, and generic403 clears protected data',async({page})=>{
  await login(page);
  let fail=true;
  await page.route('**/audit-events/search',async route=>{
    if(fail){fail=false;await route.fulfill({status:503,contentType:'application/json',body:JSON.stringify({error:'SERVER_ERROR'})});}
    else await route.continue();
  });
  await page.goto('/workspace/audit');await expect(page.getByRole('button',{name:'Thử lại',exact:true})).toBeVisible();
  await page.getByRole('button',{name:'Thử lại',exact:true}).click();await expect(page.getByRole('table')).toBeVisible();
  await page.goto(`/workspace/audit?id=APPLICATION:${crypto.randomUUID()}`);
  await expect(page.getByText(/Không tìm thấy dữ liệu/).first()).toBeVisible();
  await page.route('**/audit-events/search',route=>route.fulfill({status:403,contentType:'application/json',body:JSON.stringify({error:'FORBIDDEN'})}));
  await page.goto('/workspace/audit');await expect(page.getByRole('table')).toHaveCount(0);
  await expect(page.getByText('Bạn không có quyền xem nhật ký kiểm toán.',{exact:true})).toBeVisible();
});

test('P6D pagination carries the server boundary and patient detail uses named fields',async({page},info)=>{
  test.setTimeout(90000);
  const person=await patient();
  for(let i=0;i<21;i++)await patient();
  await login(page);
  let referenceRequests=0;page.on('request',r=>{if(r.url().includes('/audit-references/'))referenceRequests++;});
  const loaded=page.waitForResponse(r=>r.url().endsWith('/audit-events/search'));
  await page.goto('/workspace/audit');const first=await (await loaded).json();
  const next=page.waitForResponse(r=>r.url().endsWith('/audit-events/search')&&r.request().postDataJSON()?.page===1);
  await page.getByRole('button',{name:'Trang sau',exact:true}).click();const response=await next;
  expect(response.request().postDataJSON().asOf).toBe(first.asOf);
  const second=await response.json();expect(second.totalElements).toBe(first.totalElements);
  const ids=new Set(first.items.map((row:{id:string})=>row.id));
  expect(second.items.some((row:{id:string})=>ids.has(row.id))).toBe(false);
  expect(referenceRequests).toBe(0);
  await page.goto('/workspace/patient-audit');
  await page.getByRole('searchbox',{name:/Bệnh nhân/}).fill(person.code);
  await page.locator('#filter-patient-audit-patientId').selectOption(person.id);
  await page.getByRole('button',{name:'Áp dụng bộ lọc',exact:true}).click();
  await page.getByRole('table').getByRole('button',{name:/^Chi tiết/}).first().click();
  const detail=page.locator('.detail-panel');
  await expect(detail).toContainText(person.fullName);
  await expect(detail).toContainText(person.code);
  await expect(detail).toContainText('Người thực hiện');
  await info.attach('P6D-patient-audit-named-detail',{body:await detail.screenshot(),contentType:'image/png'});
});

test('P6D real non-auditor sees the exact denial without an audit read grant',async({page})=>{
  await login(page,'cashier');
  const csrf=await (await page.request.get('/api/auth/csrf')).json();
  const denied=await page.request.post(prefix+'/audit-events/search',{data:{from:new Date(Date.now()-3600000).toISOString(),to:new Date().toISOString()},
    headers:{[csrf.headerName]:csrf.token,'X-Medora-Actor':fixture.actors.cashier,'X-Medora-Facility':fixture.facilityId}});
  expect(denied.status()).toBe(403);
  for(const path of ['audit','patient-audit']) {
    await page.goto(`/workspace/${path}`);
    await expect(page.getByText('Bạn không có quyền xem nhật ký kiểm toán.',{exact:true})).toBeVisible();
    await expect(page.getByRole('table')).toHaveCount(0);
  }
});
