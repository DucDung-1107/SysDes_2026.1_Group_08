import {test,expect,type Browser,type Locator,type Page} from '@playwright/test';
import {readFileSync} from 'node:fs';
import {displayDateInput,localDateTime} from '../src/lib/contracts';

const fixture = JSON.parse(readFileSync(process.env.MEDORA_BROWSER_FIXTURE!,'utf8'));
test.use({timezoneId:'America/Los_Angeles'});
const clinicTime = (instant:string) => displayDateInput(localDateTime(instant),true);

async function signIn(page:Page,username='qa.reception',navigate=true) {
  if (navigate) await page.goto('/');
  await page.getByLabel('Tên đăng nhập',{exact:true}).fill(username);
  await page.getByLabel('Mật khẩu',{exact:true}).fill(fixture.password);
  await page.getByRole('button',{name:'Đăng nhập',exact:true}).click();
  await expect(page.getByRole('button',{name:'Đăng xuất'})).toBeVisible();
}
async function language(page:Page,value:'vi'|'en') {
  const dialog=page.getByRole('dialog');
  await (await dialog.count() ? dialog.locator('.language-switch select') : page.locator('.language-switch select')).selectOption(value);
  await expect(page.locator('html')).toHaveAttribute('lang',value);
}
async function patientDraft(page:Page,name:string) {
  await page.goto('/workspace/patients');
  await page.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true}).click();
  const dialog = page.getByRole('dialog');
  await dialog.getByLabel('Họ và tên',{exact:false}).fill(name);
  await dialog.getByLabel('Ngày sinh',{exact:false}).fill('02/01/2000');
  await dialog.getByRole('combobox',{name:/^Giới tính/}).selectOption('UNKNOWN');
  return dialog;
}
async function createPatient(page:Page,name:string) {
  const dialog = await patientDraft(page,name);
  const pending = page.waitForResponse(response => response.url().endsWith('/patients') && response.request().method()==='POST');
  await dialog.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true}).click();
  const response = await pending;
  expect(response.status()).toBe(201);
  const patient = await response.json();
  await dialog.getByRole('button',{name:'Đóng',exact:true}).click();
  return patient;
}
async function fillBooking(dialog:Locator,name:string,instant:string) {
  const patient = dialog.getByRole('combobox',{name:/^Bệnh nhân/});
  await expect(patient.locator('option').filter({hasText:name})).toHaveCount(1);
  await patient.selectOption((await patient.locator('option').filter({hasText:name}).getAttribute('value'))!);
  const doctor = dialog.getByRole('combobox',{name:/^Bác sĩ phụ trách/});
  await expect(doctor.locator('option').filter({hasText:'qa.doctor'})).toHaveCount(1);
  await doctor.selectOption({label:'Synthetic doctor · qa.doctor'});
  const service = dialog.getByRole('combobox',{name:/^Dịch vụ khám/});
  await expect(service.locator('option').filter({hasText:'KHAM'})).toHaveCount(1);
  await service.selectOption({label:'QA consultation · KHAM'});
  const room = dialog.getByRole('combobox',{name:/^Phòng/});
  await expect(room.locator('option').filter({hasText:'P101'})).toHaveCount(1);
  await room.selectOption({label:'QA consultation room · P101'});
  await dialog.getByLabel('Bắt đầu khám',{exact:false}).fill(clinicTime(instant));
}
async function adminClient(browser:Browser) {
  const context = await browser.newContext();
  const base = 'http://127.0.0.1:3108';
  const csrf = await (await context.request.get(base+'/api/auth/csrf')).json();
  expect((await context.request.post(base+'/api/auth/login',{form:{username:'qa.admin',password:fixture.password},
    headers:{[csrf.headerName]:csrf.token}})).status()).toBe(204);
  const me = await (await context.request.get(base+'/api/auth/me')).json();
  return {context,base,headers:{'X-Medora-Actor':me.id,'X-Medora-Facility':fixture.facilityId}};
}
async function revokeReception(browser:Browser) {
  const admin = await adminClient(browser);
  try {
    const path = admin.base+`/api/admin/facilities/${fixture.facilityId}/accounts`;
    const accounts = await (await admin.context.request.get(path,{headers:admin.headers})).json();
    const account = accounts.items.find((item:{username:string}) => item.username==='qa.reception');
    expect(account).toBeTruthy();
    const csrf = await (await admin.context.request.get(admin.base+'/api/auth/csrf')).json();
    expect((await admin.context.request.post(path+`/${account.id}/revoke-sessions`,{
      headers:{...admin.headers,[csrf.headerName]:csrf.token},data:{version:account.version}})).status()).toBe(200);
  } finally {await admin.context.close();}
}

test('locale changes preserve a filled draft, strict dates and its current record context',async ({page},info) => {
  await signIn(page);
  const dialog = await patientDraft(page,'Synthetic locale draft');
  await language(page,'en');
  await expect(dialog.getByLabel('Full name',{exact:false})).toHaveValue('Synthetic locale draft');
  await expect(dialog.getByLabel('Date of birth',{exact:false})).toHaveValue('02/01/2000');
  await expect(dialog.getByLabel('Date of birth',{exact:false})).toHaveAttribute('placeholder','dd/MM/yyyy');
  await expect(dialog.getByRole('heading',{name:'Create patient record'})).toBeVisible();
  await expect(page.locator('[data-translation-fallback]')).toHaveCount(0);
  await dialog.screenshot({path:info.outputPath('patient-draft-english.png'),animations:'disabled'});
  await language(page,'vi');
  await expect(dialog.getByLabel('Họ và tên',{exact:false})).toHaveValue('Synthetic locale draft');
  await dialog.screenshot({path:info.outputPath('patient-draft-vietnamese.png'),animations:'disabled'});
});

test('English pilot creates a patient and booking with named references and fixed 24-hour time',async ({page},info) => {
  await signIn(page);
  const name = 'Synthetic English pilot';
  const dialog = await patientDraft(page,name);
  await language(page,'en');
  const created = page.waitForResponse(response => response.url().endsWith('/patients') && response.request().method()==='POST');
  await dialog.getByRole('button',{name:'Create patient record',exact:true}).click();
  const createdResponse=await created;
  expect(createdResponse.status()).toBe(201);
  const patient=await createdResponse.json();
  await page.context().grantPermissions(['clipboard-read','clipboard-write'],{origin:'http://127.0.0.1:3108'});
  await dialog.getByRole('button',{name:'Copy reference',exact:true}).click();
  expect(await page.evaluate(()=>navigator.clipboard.readText())).toBe(patient.code);
  await dialog.getByRole('button',{name:'Close',exact:true}).click();
  await language(page,'vi');
  await page.goto('/workspace/appointments');
  await page.getByRole('button',{name:'Tạo lịch hẹn',exact:true}).click();
  const booking = page.getByRole('dialog');
  const instant = new Date(Date.parse(fixture.startsAt)+6*3600_000).toISOString();
  await fillBooking(booking,name,instant);
  await language(page,'en');
  const pending = page.waitForResponse(response => response.url().endsWith('/appointments') && response.request().method()==='POST');
  await booking.getByRole('button',{name:'Book appointment',exact:true}).click();
  const saved = await pending;
  expect(saved.status()).toBe(201);
  expect(saved.request().postDataJSON().startsAt).toBe(instant);
  await expect(booking).toContainText('The server confirmed this request.');
  await expect(booking).toContainText(clinicTime(instant));
  await expect(page.locator('[data-translation-fallback]')).toHaveCount(0);
  await booking.screenshot({path:info.outputPath('booking-english-confirmed.png'),animations:'disabled'});
});

test('filters retain pending invalid values and search terms never enter URL or request queries',async ({page}) => {
  await signIn(page);
  await page.goto('/workspace/patients');
  const toggle = page.getByRole('button',{name:'Bộ lọc',exact:true});
  await expect(toggle).toHaveAttribute('aria-expanded','false');
  await toggle.click();
  const search = page.getByLabel('Tìm bệnh nhân',{exact:false});
  const term = 'Synthetic body search';
  await search.fill(term);
  const pending = page.waitForResponse(response => response.url().endsWith('/patients/search') && response.request().method()==='POST');
  await page.getByRole('button',{name:'Áp dụng bộ lọc'}).click();
  const response = await pending;
  expect(response.request().postDataJSON().q).toBe(term);
  expect(page.url()).not.toContain('q=');
  expect(page.url()).not.toContain('Synthetic');
  await toggle.click();
  await search.fill('x');
  await page.getByRole('button',{name:'Áp dụng bộ lọc'}).click();
  await expect(search).toHaveValue('x');
  await expect(page.getByText('Nhập ít nhất 2 ký tự để tìm, hoặc để trống để xem danh sách.',{exact:true}).first()).toBeVisible();
  await expect(page.locator('.filters [tabindex="-1"]').first()).toBeFocused();
  await page.getByRole('button',{name:'Đặt lại',exact:true}).click();
  await toggle.click();
  await expect(search).toHaveValue('');
});

for (const recovery of ['read','resend'] as const) {
  test(`uncertain booking ${recovery} recovers the committed request without a new intent`,async ({page},info) => {
    await signIn(page);
    const name = 'Synthetic uncertain '+recovery;
    await createPatient(page,name);
    await page.goto('/workspace/appointments');
    await page.getByRole('button',{name:'Tạo lịch hẹn',exact:true}).click();
    const dialog = page.getByRole('dialog');
    const instant = new Date(Date.parse(fixture.startsAt)+(recovery==='read' ? 4 : 5)*3600_000).toISOString();
    await fillBooking(dialog,name,instant);
    const requests:{body:string|null;key:string|undefined}[] = [];
    let committed:{id:string;code:string}|undefined;
    await page.route('**/api/facilities/*/appointments',async route => {
      if (route.request().method()!=='POST') return route.continue();
      requests.push({body:route.request().postData(),key:route.request().headers()['idempotency-key']});
      if (requests.length===1) {
        const response = await route.fetch();
        expect(response.status()).toBe(201);
        committed = await response.json();
        await route.abort('failed'); // Inject a lost response after an actual API commit.
      } else await route.continue();
    });
    await dialog.getByRole('button',{name:'Tạo lịch hẹn',exact:true}).click();
    await expect(dialog.getByText('Chưa xác định được kết quả.',{exact:false})).toBeVisible();
    await expect(dialog.getByLabel('Bắt đầu khám',{exact:false})).toBeDisabled();
    if (recovery==='read') await dialog.getByRole('button',{name:'Kiểm tra trạng thái đã ghi nhận (chỉ đọc)',exact:true}).click();
    else await dialog.getByRole('button',{name:'Gửi lại đúng yêu cầu cũ (có thể ghi dữ liệu)',exact:true}).click();
    await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toBeVisible();
    await expect(dialog).toContainText('Đây là kết quả đã ghi nhận của yêu cầu.');
    expect(committed).toBeTruthy();
    await expect(dialog.getByText(committed!.code,{exact:true})).toBeVisible();
    expect(requests).toHaveLength(recovery==='read' ? 1 : 2);
    if (requests.length===2) expect(requests[1]).toEqual(requests[0]);
    await dialog.screenshot({path:info.outputPath(`booking-uncertain-${recovery}-recovered.png`),animations:'disabled'});
  });
}

test('real session revocation restores a safe draft only after the same account signs in',async ({page,browser}) => {
  await signIn(page);
  const dialog = await patientDraft(page,'Synthetic same-identity canary');
  await revokeReception(browser);
  const rejected = page.waitForResponse(response => response.url().endsWith('/patients') && response.request().method()==='POST');
  await dialog.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true}).click();
  expect((await rejected).status()).toBe(401);
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(page.getByText('Synthetic same-identity canary')).toHaveCount(0);
  await signIn(page,'qa.reception',false);
  await page.getByRole('button',{name:'Khôi phục bản nháp',exact:true}).click();
  const restored=page.getByRole('dialog');
  await expect(restored.getByLabel('Họ và tên',{exact:false})).toHaveValue('Synthetic same-identity canary');
  const saved=page.waitForResponse(response=>response.url().endsWith('/patients')&&response.request().method()==='POST');
  await restored.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true}).click();
  expect((await saved).status()).toBe(201);
  await expect(restored.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toBeVisible();
  expect(await page.evaluate(() => Object.keys(localStorage))).not.toContain('Synthetic same-identity canary');
});

test('a different account cannot restore the previous account draft after revocation',async ({page,browser}) => {
  await signIn(page);
  const dialog = await patientDraft(page,'Synthetic other-identity canary');
  await revokeReception(browser);
  await dialog.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true}).click();
  await expect(page.getByRole('button',{name:'Đăng nhập',exact:true})).toBeVisible();
  await signIn(page,'qa.admin',false);
  await expect(page.getByRole('button',{name:'Khôi phục bản nháp',exact:true})).toHaveCount(0);
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(page.locator('body')).not.toContainText('Synthetic other-identity canary');
});

test('a real cookie identity change is rejected on the next protected read and clears old data',async ({page,context}) => {
  await signIn(page);
  await page.goto('/workspace/patients');
  await expect(page.getByRole('button',{name:'Tải lại',exact:true})).toBeEnabled();
  const csrf = await (await context.request.get('/api/auth/csrf')).json();
  expect((await context.request.post('/api/auth/login',{form:{username:'qa.admin',password:fixture.password},
    headers:{[csrf.headerName]:csrf.token}})).status()).toBe(204);
  const rejected = page.waitForResponse(response => response.url().includes('/api/facilities/')
    && response.url().includes('/appointments?') && response.request().method()==='GET');
  await page.getByRole('link',{name:'Lịch hẹn',exact:true}).click();
  const response = await rejected;
  expect(response.status()).toBe(409);
  expect((await response.json()).error).toBe('CONTEXT_MISMATCH');
  await expect(page.getByRole('button',{name:'Đăng nhập',exact:true})).toBeVisible();
  await expect(page.locator('.app-shell')).toHaveCount(0);
  await expect(page.getByRole('button',{name:'Khôi phục bản nháp',exact:true})).toHaveCount(0);
});

test('non-JSON upload-size failures remain localized and show no false success',async ({page}) => {
  await signIn(page);
  const dialog = await patientDraft(page,'Synthetic proxy failure');
  await page.route('**/api/facilities/*/patients',route => route.request().method()==='POST'
    ? route.fulfill({status:413,contentType:'text/html',body:'synthetic upstream detail'}) : route.continue());
  await dialog.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true}).click();
  await expect(dialog.getByRole('alert')).toContainText('Tệp vượt quá giới hạn 10 MiB.');
  await expect(dialog).not.toContainText('synthetic upstream detail');
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toHaveCount(0);
});

test('mobile keyboard interaction and reduced motion keep validation reachable',async ({page},info) => {
  await page.setViewportSize({width:390,height:844});
  await page.emulateMedia({reducedMotion:'reduce'});
  await signIn(page);
  await createPatient(page,'Synthetic mobile existing patient');
  await page.goto('/workspace/patients');
  const create = page.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true});
  await create.focus();
  await page.keyboard.press('Enter');
  const dialog = page.getByRole('dialog');
  await dialog.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true}).click();
  await expect(dialog.locator('.notice.error[tabindex="-1"]')).toBeFocused();
  await dialog.getByRole('link',{name:/^Họ và tên:/}).click();
  await expect(dialog.getByLabel('Họ và tên',{exact:false})).toBeFocused();
  const geometry=await page.evaluate(() => ({viewport:innerWidth,width:document.documentElement.scrollWidth,
    overflow:[...document.querySelectorAll('body *')].filter(element => element.getBoundingClientRect().right > innerWidth + 1)
      .slice(0,12).map(element => ({tag:element.tagName,className:element.className,width:element.getBoundingClientRect().width,
        right:element.getBoundingClientRect().right,parent:element.parentElement?.className,
        parentWidth:element.parentElement?.getBoundingClientRect().width,parentOverflow:element.parentElement?getComputedStyle(element.parentElement).overflowX:''}))}));
  await info.attach('mobile-geometry',{body:JSON.stringify(geometry),contentType:'application/json'});
  expect(geometry.width).toBeLessThanOrEqual(geometry.viewport);
  await page.screenshot({path:info.outputPath('mobile-validation-keyboard.png'),fullPage:true,animations:'disabled'});
});

test('stale account edits explicitly compare and preserve a concurrent untouched email change',async ({page,browser}) => {
  await signIn(page,'qa.admin');
  await page.goto('/workspace/accounts');
  const row=page.getByRole('row').filter({hasText:'qa.nurse'});
  await row.getByRole('button',{name:/^Chi tiết/}).click();
  await page.getByRole('button',{name:'Sửa thông tin tài khoản',exact:true}).click();
  const dialog=page.getByRole('dialog');
  await dialog.getByLabel('Tên hiển thị',{exact:false}).fill('Synthetic local name edit');
  const admin=await adminClient(browser);
  try {
    const accountsPath=admin.base+`/api/admin/facilities/${fixture.facilityId}/accounts`;
    const accounts=await (await admin.context.request.get(accountsPath,{headers:admin.headers})).json();
    const account=accounts.items.find((item:{username:string})=>item.username==='qa.nurse');
    const csrf=await (await admin.context.request.get(admin.base+'/api/auth/csrf')).json();
    expect((await admin.context.request.put(accountsPath+'/'+account.id,{headers:{...admin.headers,[csrf.headerName]:csrf.token},
      data:{displayName:account.displayName,status:account.status,email:'qa.concurrent@example.test',version:account.version}})).status()).toBe(200);
    await dialog.getByRole('checkbox',{name:/^Lưu thông tin và trạng thái tài khoản/}).check();
    const rejected=page.waitForResponse(response=>response.url().endsWith('/accounts/'+account.id)&&response.request().method()==='PUT');
    await dialog.getByRole('button',{name:'Sửa thông tin tài khoản',exact:true}).click();
    expect((await rejected).status()).toBe(409);
    await dialog.getByRole('button',{name:'Tải bản mới, giữ nội dung đang nhập',exact:true}).click();
    await expect(dialog.locator('.reconciliation')).toContainText('qa.concurrent@example.test');
    await dialog.getByRole('checkbox',{name:/^Tôi đã đối chiếu: gửi các trường tôi đã sửa/}).check();
    await expect(dialog.getByLabel('Email công việc',{exact:false})).toHaveValue('qa.concurrent@example.test');
    await expect(dialog.getByLabel('Tên hiển thị',{exact:false})).toHaveValue('Synthetic local name edit');
    await dialog.getByRole('checkbox',{name:/^Lưu thông tin và trạng thái tài khoản/}).check();
    const saved=page.waitForResponse(response=>response.url().endsWith('/accounts/'+account.id)&&response.request().method()==='PUT');
    await dialog.getByRole('button',{name:'Sửa thông tin tài khoản',exact:true}).click();
    const response=await saved;
    expect(response.status()).toBe(200);
    expect(response.request().postDataJSON().email).toBe('qa.concurrent@example.test');
    expect((await response.json()).displayName).toBe('Synthetic local name edit');
  } finally {await admin.context.close();}
});

test('the quarantined draft expires after five minutes using an injected clock advance',async ({page,browser}) => {
  await signIn(page);
  const dialog=await patientDraft(page,'Synthetic expiring draft canary');
  await revokeReception(browser);
  await dialog.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true}).click();
  await expect(page.getByRole('button',{name:'Đăng nhập',exact:true})).toBeVisible();
  await signIn(page,'qa.reception',false);
  await expect(page.getByRole('button',{name:'Khôi phục bản nháp',exact:true})).toBeVisible();
  await page.evaluate(()=>{const original=Date.now; Date.now=()=>original()+300_001;});
  await expect(page.getByRole('button',{name:'Khôi phục bản nháp',exact:true})).toHaveCount(0);
  await expect(page.locator('body')).not.toContainText('Synthetic expiring draft canary');
});

test('injected BFCache lifecycle removes protected forms and never restores a hidden-page draft',async ({page}) => {
  await signIn(page);
  await patientDraft(page,'Synthetic hidden-page canary');
  await page.evaluate(()=>window.dispatchEvent(new PageTransitionEvent('pagehide',{persisted:true})));
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(page.locator('.app-shell')).toHaveCount(0);
  await page.evaluate(()=>window.dispatchEvent(new PageTransitionEvent('pageshow',{persisted:true})));
  await expect(page.getByRole('button',{name:'Đăng xuất'})).toBeVisible();
  await expect(page.getByRole('button',{name:'Khôi phục bản nháp',exact:true})).toHaveCount(0);
  await expect(page.locator('body')).not.toContainText('Synthetic hidden-page canary');
});
