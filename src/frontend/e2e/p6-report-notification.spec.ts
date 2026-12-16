import {test,expect,request,type Page,type APIRequestContext} from '@playwright/test';
import {readFileSync} from 'node:fs';
const fixture=JSON.parse(readFileSync(process.env.MEDORA_BROWSER_FIXTURE!,'utf8'));
const prefix=`/api/facilities/${fixture.facilityId}`;

async function actor(name:string) {
  const api=await request.newContext({baseURL:fixture.apiOrigin});
  const csrf=await(await api.get('/api/auth/csrf')).json();
  expect((await api.post('/api/auth/login',{form:{username:`qa.${name}`,password:fixture.password},headers:{[csrf.headerName]:csrf.token}})).status()).toBe(204);
  return api;
}
async function call(api:APIRequestContext,name:string,method:string,path:string,data?:unknown,key?:string) {
  const csrf=await(await api.get('/api/auth/csrf')).json();
  return api.fetch(prefix+path,{method,data,headers:{[csrf.headerName]:csrf.token,'X-Medora-Actor':fixture.actors[name],
    'X-Medora-Facility':fixture.facilityId,...key?{'Idempotency-Key':key}:{}}});
}
async function login(page:Page,name:string) {
  await page.goto('/');
  const username=page.getByLabel('Tên đăng nhập',{exact:true});
  const logout=page.getByRole('button',{name:'Đăng xuất',exact:true});
  await expect(username.or(logout)).toBeVisible();
  if(await logout.isVisible()){await logout.click();await expect(username).toBeVisible();}
  await username.fill(`qa.${name}`);
  await page.getByLabel('Mật khẩu',{exact:true}).fill(fixture.password);
  await page.getByRole('button',{name:'Đăng nhập',exact:true}).click();
  await expect(page.getByRole('button',{name:'Đăng xuất',exact:true})).toBeVisible();
}
async function submit(page:Page,label:string) {
  const dialog=page.getByRole('dialog');const confirm=dialog.locator('.confirmation input');
  if(await confirm.count())await confirm.check();
  await dialog.getByRole('button',{name:label,exact:true}).click();
}
async function closeSuccess(page:Page) {
  const dialog=page.getByRole('dialog');await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toBeVisible();
  await dialog.getByRole('button',{name:'Đóng',exact:true}).click();await expect(dialog).toHaveCount(0);
}

test('P6E actual report CSV downloads with exact header; cashier has no export action',async({page},info)=>{
  await login(page,'manager');await page.goto('/workspace/revenue');
  await expect(page.locator('.record-details').first()).toBeVisible();
  await page.getByRole('button',{name:'Xuất thu chi CSV',exact:true}).click();
  const downloading=page.waitForEvent('download');await submit(page,'Xuất thu chi CSV');
  const file=await downloading;expect(file.suggestedFilename()).toBe('medora-revenue.csv');
  expect(readFileSync((await file.path())!,'utf8')).toMatch(/^from,to,currency,paymentsReceived,refundsCompleted,netCash\r\n/);
  await closeSuccess(page);await page.screenshot({path:info.outputPath('reports-csv-confirmed.png'),fullPage:true});
  await login(page,'cashier');await page.goto('/workspace/revenue');
  await expect(page.locator('.record-details').first()).toBeVisible();await expect(page.getByRole('button',{name:'Xuất thu chi CSV',exact:true})).toHaveCount(0);
});

test('P6E injected truncation and server failure, plus real empty invoice page, create no download',async({page},info)=>{
  await login(page,'manager');await page.goto('/workspace/revenue');let downloads=0;page.on('download',()=>downloads++);
  let confirmations=0;page.on('dialog',async dialog=>{confirmations++;await dialog.accept();});
  await page.route('**/reports/revenue.csv?*',async route=>{
    const response=await route.fetch();const body=await response.text();
    await route.fulfill({response,body:body.slice(0,-5)});
  });
  await page.getByRole('button',{name:'Xuất thu chi CSV',exact:true}).click();await submit(page,'Xuất thu chi CSV');
  await expect(page.getByRole('dialog')).toContainText('Tệp báo cáo chưa đầy đủ');expect(downloads).toBe(0);
  await page.screenshot({path:info.outputPath('reports-corrupt-no-download.png'),fullPage:true});
  await page.getByRole('dialog').getByRole('button',{name:'Hủy',exact:true}).click();await expect(page.getByRole('dialog')).toHaveCount(0);
  expect(confirmations).toBe(0);
  await page.unroute('**/reports/revenue.csv?*');
  await page.route('**/reports/revenue.csv?*',route=>route.fulfill({status:500,contentType:'application/json',body:JSON.stringify({error:'SERVER_ERROR'})}));
  await page.getByRole('button',{name:'Xuất thu chi CSV',exact:true}).click();await submit(page,'Xuất thu chi CSV');
  await expect(page.getByRole('dialog').getByRole('alert')).toBeVisible();expect(downloads).toBe(0);
  await page.getByRole('dialog').getByRole('button',{name:'Hủy',exact:true}).click();await expect(page.getByRole('dialog')).toHaveCount(0);
  expect(confirmations).toBe(0);
  await page.getByRole('button',{name:'Xuất trang hóa đơn CSV',exact:true}).click();await submit(page,'Xuất trang hóa đơn CSV');
  await expect(page.getByRole('dialog')).toContainText('Không có hóa đơn');expect(downloads).toBe(0);
});

test('P6F named send recovers a real committed lost reply once, then private inbox marks read',async({page},info)=>{
  const manager=await actor('manager'),reception=await actor('reception');
  try {
    const code=`N_${Date.now()}`;
    await login(page,'manager');await page.goto('/workspace/notification-templates');
    await page.getByRole('button',{name:'Tạo mẫu thông báo',exact:true}).click();
    let dialog=page.getByRole('dialog');await dialog.getByLabel('Mã mẫu',{exact:false}).fill(code);
    await dialog.getByLabel('Nội dung mẫu',{exact:false}).fill('Unsupported {{patientName}}');await submit(page,'Tạo mẫu thông báo');
    await expect(dialog.locator('#action-create-template-body-error')).toBeVisible();
    await dialog.getByLabel('Nội dung mẫu',{exact:false}).fill('Synthetic appointment {{appointmentId}} at {{startsAt}}');
    await submit(page,'Tạo mẫu thông báo');await closeSuccess(page);
    const templates=await(await call(manager,'manager','POST','/notification-templates/search',{q:code})).json();const template=templates.items[0];
    await page.goto(`/workspace/notification-templates?id=${template.id}`);
    await page.getByRole('button',{name:'Sửa mẫu thông báo',exact:true}).click();dialog=page.getByRole('dialog');
    await dialog.getByLabel('Nội dung mẫu',{exact:false}).fill('Synthetic appointment {{appointmentId}} at {{startsAt}} edited');
    expect((await call(manager,'manager','PUT',`/notification-templates/${template.id}`,
      {version:0,code,body:'Synthetic competing template edit',enabled:true})).status()).toBe(200);
    await submit(page,'Sửa mẫu thông báo');
    await expect(dialog.getByRole('button',{name:'Tải bản mới, giữ nội dung đang nhập',exact:true})).toBeVisible();
    await dialog.getByRole('button',{name:'Tải bản mới, giữ nội dung đang nhập',exact:true}).click();
    await expect(dialog.getByLabel('Nội dung mẫu',{exact:false})).toHaveValue('Synthetic appointment {{appointmentId}} at {{startsAt}} edited');
    await dialog.locator('.reconciliation input[type=checkbox]').check();
    await submit(page,'Sửa mẫu thông báo');await closeSuccess(page);
    const person=await(await call(reception,'reception','POST','/patients',{fullName:`Synthetic notify ${Date.now()}`,dateOfBirth:'2000-01-02',sex:'UNKNOWN'})).json();
    const booked=await call(reception,'reception','POST','/appointments',{patientId:person.id,providerId:fixture.actors.doctor,
      roomId:fixture.roomId,serviceId:fixture.serviceId,startsAt:new Date(Date.parse(fixture.startsAt)+7200000).toISOString()},`notify-browser-${Date.now()}`);
    expect(booked.status()).toBe(201);const appointment=await booked.json();
    await login(page,'reception');await page.goto('/workspace/notifications');
    await page.getByRole('button',{name:'Gửi thông báo nội bộ',exact:true}).click();dialog=page.getByRole('dialog');
    await dialog.getByRole('searchbox',{name:/Mẫu thông báo/}).fill(code);await dialog.locator('#action-queue-notification-templateId').selectOption(template.id);
    await dialog.getByRole('searchbox',{name:/Mã lịch hẹn/}).fill(appointment.code);await dialog.locator('#action-queue-notification-appointmentId').selectOption(appointment.id);
    await dialog.getByRole('searchbox',{name:/Người nhận/}).fill('qa.doctor');await dialog.locator('#action-queue-notification-recipientId').selectOption(fixture.actors.doctor);
    let sent=0,notification='';
    await page.route('**/notifications',async route=>{
      if(route.request().method()!=='POST'){await route.continue();return;}
      sent++;const response=await route.fetch();expect(response.status()).toBe(200);notification=(await response.json()).id;await route.abort('failed');
    });
    await submit(page,'Gửi thông báo nội bộ');
    const check=dialog.getByRole('button',{name:'Kiểm tra trạng thái đã ghi nhận (chỉ đọc)',exact:true});await expect(check).toBeVisible();await check.click();
    await closeSuccess(page);expect(sent).toBe(1);
    await page.goto(`/workspace/notifications?id=${notification}`);
    await expect(page.locator('.detail-panel')).toContainText('Synthetic doctor');
    await expect.poll(async()=> (await(await call(reception,'reception','GET',`/notifications/${notification}`)).json()).status).toBe('DELIVERED');
    await page.screenshot({path:info.outputPath('notification-recovered-named.png'),fullPage:true});
    await login(page,'doctor');await page.goto(`/workspace/inbox?id=${notification}`);
    await expect(page.locator('.detail-panel')).toContainText('Synthetic appointment');
    let reads=0;const keys:string[]=[];
    await page.route(`**/inbox/${notification}/read`,async route=>{
      reads++;keys.push(route.request().headers()['idempotency-key']);
      const response=await route.fetch();expect(response.status()).toBe(200);
      if(reads===1)await route.abort('failed');else await route.fulfill({response});
    });
    await page.getByRole('button',{name:'Đánh dấu đã đọc',exact:true}).click();await submit(page,'Đánh dấu đã đọc');
    await page.getByRole('dialog').getByRole('button',{name:'Gửi lại đúng yêu cầu cũ (có thể ghi dữ liệu)',exact:true}).click();await closeSuccess(page);
    expect(reads).toBe(2);expect(keys[0]).toBeTruthy();expect(keys[1]).toBe(keys[0]);
    await expect(page.getByRole('button',{name:'Đánh dấu đã đọc',exact:true})).toHaveCount(0);
    await login(page,'otherdoctor');await page.goto(`/workspace/inbox?id=${notification}`);
    await expect(page.getByText(/Không tìm thấy dữ liệu/).first()).toBeVisible();
  } finally {await manager.dispose();await reception.dispose();}
});
