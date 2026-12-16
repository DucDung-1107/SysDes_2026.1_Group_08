import {test,expect,request,type APIRequestContext,type Page} from '@playwright/test';
import {readFileSync} from 'node:fs';

const fixture=JSON.parse(readFileSync(process.env.MEDORA_BROWSER_FIXTURE!,'utf8'));
const prefix=`/api/facilities/${fixture.facilityId}`;

async function actor(name:string) {
  const api=await request.newContext({baseURL:fixture.apiOrigin});
  const csrf=await (await api.get('/api/auth/csrf')).json();
  expect((await api.post('/api/auth/login',{form:{username:`qa.${name}`,password:fixture.password},
    headers:{[csrf.headerName]:csrf.token}})).status()).toBe(204);
  return api;
}
async function call(api:APIRequestContext,name:string,method:string,path:string,data?:unknown) {
  const csrf=await (await api.get('/api/auth/csrf')).json();
  return api.fetch(prefix+path,{method,data,headers:{[csrf.headerName]:csrf.token,
    'X-Medora-Actor':fixture.actors[name],'X-Medora-Facility':fixture.facilityId}});
}
async function login(page:Page,name:string) {
  await page.goto('/');
  await page.getByLabel('Tên đăng nhập',{exact:true}).fill(`qa.${name}`);
  await page.getByLabel('Mật khẩu',{exact:true}).fill(fixture.password);
  await page.getByRole('button',{name:'Đăng nhập',exact:true}).click();
  await expect(page.getByRole('button',{name:'Đăng xuất',exact:true})).toBeVisible();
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
function wallTime(time:number) {
  return new Intl.DateTimeFormat('en-GB',{timeZone:'Asia/Ho_Chi_Minh',day:'2-digit',month:'2-digit',year:'numeric',
    hour:'2-digit',minute:'2-digit',hourCycle:'h23'}).format(new Date(time)).replace(',','');
}

test('P6C diagnosis creation, duplicate feedback, stale recovery and protected global entry',async({page},info)=>{
  const code=`B-${crypto.randomUUID().slice(0,12).toUpperCase()}`;
  const api=await actor('manager');
  try {
    await login(page,'manager');await page.goto('/workspace/diagnosis-admin');
    await page.getByRole('button',{name:'Thêm mã chẩn đoán',exact:true}).click();
    let dialog=page.getByRole('dialog');
    await dialog.getByLabel('Mã chẩn đoán',{exact:false}).fill(code);
    await dialog.getByLabel('Tên chẩn đoán',{exact:false}).fill('Synthetic catalog entry');
    await dialog.getByRole('checkbox',{name:'Đang sử dụng',exact:false}).check();
    await finish(page,'Thêm mã chẩn đoán');
    await page.getByRole('button',{name:'Thêm mã chẩn đoán',exact:true}).click();
    dialog=page.getByRole('dialog');
    await dialog.getByLabel('Mã chẩn đoán',{exact:false}).fill(code);
    await dialog.getByLabel('Tên chẩn đoán',{exact:false}).fill('Retain this draft');
    await dialog.getByRole('button',{name:'Thêm mã chẩn đoán',exact:true}).click();
    await expect(dialog.locator('#action-save-diagnosis-code-error')).toContainText('đã tồn tại');
    await expect(dialog.getByLabel('Tên chẩn đoán',{exact:false})).toHaveValue('Retain this draft');
    page.once('dialog',dialog=>dialog.accept());
    await dialog.getByRole('button',{name:'Hủy',exact:true}).click();
    await page.goto(`/workspace/diagnosis-admin?id=${encodeURIComponent(code)}`);
    await page.getByRole('button',{name:'Cập nhật mã chẩn đoán',exact:true}).click();
    dialog=page.getByRole('dialog');
    await dialog.getByLabel('Tên chẩn đoán',{exact:false}).fill('My retained edit');
    const current=await (await call(api,'manager','GET',`/diagnosis-catalog/entry?code=${code}`)).json();
    expect((await call(api,'manager','PUT',`/diagnosis-catalog/entry?code=${code}`,
      {name:'Concurrent edit',enabled:true,version:current.version})).status()).toBe(200);
    await dialog.getByRole('button',{name:'Cập nhật mã chẩn đoán',exact:true}).click();
    await expect(dialog.getByRole('button',{name:'Tải bản mới, giữ nội dung đang nhập',exact:true})).toBeVisible();
    await dialog.getByRole('button',{name:'Tải bản mới, giữ nội dung đang nhập',exact:true}).click();
    await expect(dialog.getByLabel('Tên chẩn đoán',{exact:false})).toHaveValue('My retained edit');
    await dialog.locator('.reconciliation input[type=checkbox]').check();
    await page.screenshot({path:info.outputPath('diagnosis-version-recovery.png'),fullPage:true});
    await finish(page,'Cập nhật mã chẩn đoán');
    await page.goto('/workspace/diagnosis-admin?id=DEMO-001');
    await expect(page.getByRole('button',{name:'Cập nhật mã chẩn đoán',exact:true})).toHaveCount(0);
    await expect(page.getByText('DEMO-001',{exact:true}).first()).toBeVisible();
  } finally {await api.dispose();}
});

test('P6C manager prices show service names, retain overlap input and recover an already ended interval',async({page},info)=>{
  const api=await actor('manager');
  try {
    const created=await call(api,'manager','POST','/services',{code:`C_${Date.now()}`,name:'Synthetic P6C price service',
      durationMinutes:20,bufferMinutes:0,enabled:true});
    expect(created.status()).toBe(201);const service=await created.json();
    const from=Date.now()+86400000;
    await login(page,'manager');await page.goto('/workspace/prices');
    await page.getByRole('button',{name:'Thêm khoảng giá',exact:true}).click();
    let dialog=page.getByRole('dialog');
    const serviceField=dialog.locator('#action-create-price-serviceId');
    await serviceField.selectOption(service.id);
    await dialog.getByLabel('Giá dịch vụ',{exact:false}).fill('123000');
    await dialog.getByLabel('Có hiệu lực từ',{exact:false}).fill(wallTime(from));
    await finish(page,'Thêm khoảng giá');
    const prices=await (await call(api,'manager','POST','/service-prices/search',{serviceId:service.id})).json();
    expect(prices.items).toHaveLength(1);const price=prices.items[0];
    await expect(page.getByRole('table').getByText('Synthetic P6C price service',{exact:true})).toBeVisible();
    await page.getByRole('button',{name:'Thêm khoảng giá',exact:true}).click();
    dialog=page.getByRole('dialog');
    await dialog.locator('#action-create-price-serviceId').selectOption(service.id);
    await dialog.getByLabel('Giá dịch vụ',{exact:false}).fill('124000');
    await dialog.getByLabel('Có hiệu lực từ',{exact:false}).fill(wallTime(from+3600000));
    await dialog.getByRole('button',{name:'Thêm khoảng giá',exact:true}).click();
    await expect(dialog.locator('#action-create-price-effectiveFrom-error')).toContainText('trùng thời gian');
    await expect(dialog.getByLabel('Giá dịch vụ',{exact:false})).toHaveValue('124000');
    page.once('dialog',dialog=>dialog.accept());await dialog.getByRole('button',{name:'Hủy',exact:true}).click();
    await page.goto(`/workspace/prices?id=${price.id}`);
    await page.getByRole('button',{name:'Kết thúc khoảng giá',exact:true}).click();
    dialog=page.getByRole('dialog');
    await expect(dialog.locator('.record-reference')).toContainText('Synthetic P6C price service');
    await dialog.getByLabel('Thời điểm kết thúc trong tương lai',{exact:false}).fill(wallTime(from+7200000));
    expect((await call(api,'manager','POST',`/service-prices/${price.id}/end`,{effectiveTo:new Date(from+3600000).toISOString()})).status()).toBe(200);
    await confirm(page);await dialog.getByRole('button',{name:'Kết thúc khoảng giá',exact:true}).click();
    await dialog.getByRole('button',{name:'Tải bản mới, giữ nội dung đang nhập',exact:true}).click();
    await expect(dialog.getByRole('button',{name:'Kết thúc khoảng giá',exact:true})).toBeDisabled();
    await page.screenshot({path:info.outputPath('price-interval-recovery.png'),fullPage:true});
  } finally {await api.dispose();}
});

test('P6C self-administration denial keeps the account draft and authenticated workspace',async({page})=>{
  await login(page,'admin');await page.goto(`/workspace/accounts?id=${fixture.actors.admin}`);
  await page.getByRole('button',{name:'Thay đổi vai trò',exact:true}).click();
  const dialog=page.getByRole('dialog');
  await expect(dialog.locator('.record-reference')).toContainText('Synthetic admin');
  await dialog.getByRole('checkbox',{name:/nurse/i}).check();
  await confirm(page);await dialog.getByRole('button',{name:'Thay đổi vai trò',exact:true}).click();
  await expect(dialog.getByRole('alert')).toContainText('Bạn không thể tự quản trị tài khoản của mình. Nhờ quản trị viên khác thực hiện.');
  await expect(dialog.getByRole('checkbox',{name:/nurse/i})).toBeChecked();
  await expect(page.getByRole('button',{name:'Đăng xuất',exact:true})).toBeVisible();
});

test('P6C used diagnosis toggle requires explicit acknowledgement and keeps the clinical history',async({page},info)=>{
  const manager=await actor('manager'),reception=await actor('reception'),doctor=await actor('doctor');
  const code=`U-${crypto.randomUUID().slice(0,12).toUpperCase()}`;
  try {
    expect((await call(manager,'manager','POST','/diagnosis-catalog',{code,name:'Synthetic used code',enabled:true})).status()).toBe(200);
    const patient=await (await call(reception,'reception','POST','/patients',{
      fullName:`Used code ${crypto.randomUUID()}`,dateOfBirth:'2000-01-02',sex:'UNKNOWN'})).json();
    const visit=await (await call(reception,'reception','POST','/check-ins',{
      patientId:patient.id,doctorId:fixture.actors.doctor,nurseId:fixture.actors.nurse,identityVerified:true})).json();
    expect((await call(doctor,'doctor','POST',`/encounters/${visit.id}/start`,{version:0})).status()).toBe(200);
    const diagnosed=await call(doctor,'doctor','POST',`/encounters/${visit.id}/diagnoses`,{code,symptoms:'Synthetic history'});
    expect(diagnosed.status()).toBe(201);const historical=await diagnosed.json();
    await login(page,'manager');await page.goto(`/workspace/diagnosis-admin?id=${code}`);
    await page.getByRole('button',{name:'Cập nhật mã chẩn đoán',exact:true}).click();
    const dialog=page.getByRole('dialog');
    await dialog.getByRole('checkbox',{name:'Đang sử dụng',exact:true}).uncheck();
    await dialog.getByRole('button',{name:'Cập nhật mã chẩn đoán',exact:true}).click();
    await expect(dialog.locator('#action-update-diagnosis-acknowledgeInUse-error')).toContainText('Xác nhận trước khi thay đổi');
    await page.screenshot({path:info.outputPath('diagnosis-in-use-warning.png'),fullPage:true});
    await dialog.getByRole('checkbox',{name:'Tôi xác nhận thay đổi trạng thái của mã đã dùng',exact:true}).check();
    await finish(page,'Cập nhật mã chẩn đoán');
    const history=await (await call(doctor,'doctor','GET',`/encounters/${visit.id}/diagnoses`)).json();
    expect(history).toContainEqual(historical);
  } finally {await Promise.all([manager.dispose(),reception.dispose(),doctor.dispose()]);}
});
