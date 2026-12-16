import {test,expect,request,type APIRequestContext,type Page} from '@playwright/test';
import {readFileSync} from 'node:fs';
import {displayDateInput,localDateTime} from '../src/lib/contracts';

const fixture = JSON.parse(readFileSync(process.env.MEDORA_BROWSER_FIXTURE!,'utf8'));
const prefix = `/api/facilities/${fixture.facilityId}`;
async function actor(name:string) {
  const api = await request.newContext({baseURL:fixture.apiOrigin});
  const csrf = await (await api.get('/api/auth/csrf')).json();
  expect((await api.post('/api/auth/login',{form:{username:`qa.${name}`,password:fixture.password},headers:{[csrf.headerName]:csrf.token}})).status()).toBe(204);
  return api;
}
async function call(api:APIRequestContext,name:string,method:string,path:string,data?:unknown) {
  const csrf = await (await api.get('/api/auth/csrf')).json();
  return api.fetch(prefix+path,{method,data,headers:{[csrf.headerName]:csrf.token,
    'X-Medora-Actor':fixture.actors[name],'X-Medora-Facility':fixture.facilityId}});
}
async function intake(name:string) {
  const api = await actor('reception');
  try {
    const response = await call(api,'reception','POST','/patients',{fullName:name,dateOfBirth:'2000-01-02',sex:'UNKNOWN'});
    expect(response.status()).toBe(201); const patient = await response.json();
    const checked = await call(api,'reception','POST','/check-ins',{patientId:patient.id,
      doctorId:fixture.actors.doctor,nurseId:fixture.actors.nurse,identityVerified:true});
    expect(checked.status()).toBe(201);
    return {patient,encounter:await checked.json()};
  } finally {await api.dispose();}
}
async function login(page:Page,name='doctor') {
  await page.goto('/');
  await page.getByLabel('Tên đăng nhập',{exact:true}).fill(`qa.${name}`);
  await page.getByLabel('Mật khẩu',{exact:true}).fill(fixture.password);
  await page.getByRole('button',{name:'Đăng nhập',exact:true}).click();
  await expect(page.getByRole('button',{name:'Đăng xuất'})).toBeVisible();
}
async function save(page:Page,label:string) {
  const dialog = page.getByRole('dialog');
  const confirmation = dialog.locator('.confirmation input');
  if (await confirmation.count()) await confirmation.check();
  await dialog.getByRole('button',{name:label,exact:true}).click();
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toBeVisible();
  await dialog.getByRole('button',{name:'Đóng',exact:true}).click();
}

async function selectAssigned(page:Page, patientName:string) {
  const table = page.getByRole('table',{name:'Lượt khám được phân công'});
  const row = table.getByRole('row').filter({hasText:patientName});
  await expect(table).toBeVisible();
  for (let index=0; !await row.count() && index<8; index++) {
    const next = page.locator('.resource-panel > .pagination').getByRole('button',{name:'Trang sau',exact:true});
    await expect(next).toBeEnabled();
    const loaded = page.waitForResponse(response => response.url().includes('/queue?'));
    await next.click(); await loaded;
    await expect(table).toBeVisible();
  }
  await row.getByRole('button').click();
  await expect(page.locator('.encounter-header')).toContainText(patientName);
}

test('assigned doctor completes the real clinical workbench, signed amendment history and closure lifecycle',async ({page,context},info) => {
  test.setTimeout(150_000);
  const {patient,encounter} = await intake('P4 synthetic full workflow');
  await login(page);
  await page.goto(`/workspace/encounters?id=${encounter.id}`);
  const header = page.locator('.encounter-header');
  await expect(header).toContainText(`Bệnh nhân: ${patient.fullName}`);
  await expect(header).toContainText(patient.code);
  await expect(header).toContainText(encounter.code);
  await expect(header).toContainText('Trạng thái lượt khám:');
  expect(await header.innerText()).not.toContain(encounter.id);
  await context.grantPermissions(['clipboard-read','clipboard-write']);
  const technical = header.locator('.technical-details');
  await technical.locator('summary').click();
  await technical.getByRole('button',{name:'Sao chép mã',exact:true}).first().click();
  expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(encounter.id);
  await technical.locator('summary').click();
  const patientLink = header.locator('a[href="/workspace/patients?id='+patient.id+'"]');
  await expect(patientLink).toBeVisible();
  const patientRead = page.waitForResponse(response => response.url().endsWith('/patients/'+patient.id) && response.request().method()==='GET');
  await patientLink.click(); expect((await patientRead).status()).toBe(200);
  await expect(page.locator('.detail-panel')).toContainText(patient.fullName);
  await page.goto('/workspace/encounters?id='+encounter.id);
  await expect(header).toContainText(patient.fullName);
  await page.getByRole('button',{name:'Bắt đầu khám',exact:true}).click();
  await save(page,'Bắt đầu khám');
  // Real rejected closure: no fake success and the record remains in consultation.
  await page.getByRole('button',{name:'Gửi kiểm tra kết thúc',exact:true}).click();
  await page.getByRole('dialog').locator('.confirmation input').check();
  const blocked = page.waitForResponse(response => response.url().endsWith('/submit-for-closure'));
  await page.getByRole('dialog').getByRole('button',{name:'Gửi kiểm tra kết thúc',exact:true}).click();
  expect((await blocked).status()).toBe(409);
  await expect(page.getByRole('dialog').getByRole('alert')).toBeVisible();
  page.once('dialog',dialog => dialog.accept());
  await page.getByRole('dialog').getByRole('button',{name:'Hủy',exact:true}).click();
  await page.getByRole('button',{name:'Chọn dịch vụ khám cho walk-in',exact:true}).click();
  await page.getByRole('dialog').getByRole('combobox',{name:/^Dịch vụ khám/}).selectOption(fixture.serviceId);
  await save(page,'Chọn dịch vụ khám cho walk-in');
  await expect(header).toContainText('QA consultation');
  await page.screenshot({path:info.outputPath('p4-encounter-header.png'),fullPage:true});
  // Screening is a nurse responsibility; keep the production role boundary intact.
  await page.getByRole('button',{name:'Đăng xuất'}).click(); await login(page,'nurse');
  await page.goto(`/workspace/encounters?id=${encounter.id}`);
  await page.getByRole('tab',{name:'Sinh hiệu',exact:true}).click();
  await page.getByRole('button',{name:'Ghi sinh hiệu',exact:true}).click();
  let dialog = page.getByRole('dialog');
  await dialog.getByLabel(/^Mạch \(lần\/phút\)/).fill('80');
  await dialog.getByLabel(/^Thời điểm đo/).fill(displayDateInput(localDateTime(new Date(Date.now()-2000).toISOString()),true));
  await dialog.getByRole('checkbox',{name:'Đã xác minh thông tin đo'}).check();
  const recordedVital=page.waitForResponse(response=>response.request().method()==='POST'&&response.url().endsWith(`/encounters/${encounter.id}/vitals`));
  await save(page,'Ghi sinh hiệu');
  const originalVital=await(await recordedVital).json();
  await page.getByRole('button',{name:'Đính chính sinh hiệu',exact:true}).click();dialog=page.getByRole('dialog');
  await expect(dialog.locator('[name="supersedesId"]')).toHaveCount(0);
  await dialog.getByLabel(/^Mạch \(lần\/phút\)/).fill('82');
  await dialog.getByLabel(/^Lý do đính chính/).fill('Synthetic corrected pulse');
  const correctedVital=page.waitForResponse(response=>response.request().method()==='POST'&&response.url().endsWith(`/encounters/${encounter.id}/vitals`));
  await save(page,'Đính chính sinh hiệu');
  expect((await correctedVital).request().postDataJSON().supersedesId).toBe(originalVital.id);
  await page.getByRole('button',{name:'Đăng xuất'}).click(); await login(page,'doctor');
  await page.goto(`/workspace/encounters?id=${encounter.id}`);
  await page.getByRole('tab',{name:'Tiền sử / dị ứng',exact:true}).click();
  await page.getByRole('button',{name:'Ghi tiền sử / dị ứng',exact:true}).click();
  dialog = page.getByRole('dialog');
  await dialog.getByRole('combobox',{name:/^Loại thông tin/}).selectOption('ALLERGY');
  await dialog.getByLabel(/^Nội dung/).fill('Synthetic narrative allergy, not a structured safety profile');
  const recordedHistory=page.waitForResponse(response=>response.request().method()==='POST'&&response.url().endsWith(`/encounters/${encounter.id}/history`));
  await save(page,'Ghi tiền sử / dị ứng');
  const originalHistory=await(await recordedHistory).json();
  await page.getByRole('button',{name:'Đính chính tiền sử',exact:true}).click();dialog=page.getByRole('dialog');
  await expect(dialog.locator('[name="supersedesId"]')).toHaveCount(0);
  await dialog.getByLabel(/^Nội dung/).fill('Synthetic corrected narrative allergy');
  await dialog.getByLabel(/^Lý do đính chính/).fill('Synthetic corrected history');
  const correctedHistory=page.waitForResponse(response=>response.request().method()==='POST'&&response.url().endsWith(`/encounters/${encounter.id}/history`));
  await save(page,'Đính chính tiền sử');
  expect((await correctedHistory).request().postDataJSON().supersedesId).toBe(originalHistory.id);
  const doctor=await actor('doctor');const nurse=await actor('nurse');
  try {
    const history=await(await call(doctor,'doctor','GET',`/encounters/${encounter.id}/history`)).json();
    const vitals=await(await call(nurse,'nurse','GET',`/encounters/${encounter.id}/vitals`)).json();
    expect(history.find((row:{id:string})=>row.id===originalHistory.id).content).toBe(originalHistory.content);
    expect(vitals.find((row:{id:string})=>row.id===originalVital.id).pulseBpm).toBe(80);
  } finally {await doctor.dispose();await nurse.dispose();}
  await page.getByRole('tab',{name:'Chẩn đoán',exact:true}).click();
  await page.getByRole('button',{name:'Ghi chẩn đoán',exact:true}).click();
  dialog = page.getByRole('dialog');
  await dialog.getByRole('combobox',{name:/^Chẩn đoán trong danh mục/}).selectOption('DEMO-001');
  await dialog.getByLabel(/^Triệu chứng/).fill('Synthetic symptoms only');
  await save(page,'Ghi chẩn đoán');
  await page.getByRole('tab',{name:'Ghi chú SOAP',exact:true}).click();
  await page.getByRole('button',{name:'Tạo ghi chú SOAP',exact:true}).click();
  dialog = page.getByRole('dialog');
  for (const [section,value] of [['S','Synthetic subjective'],['O','Synthetic objective'],['A','Synthetic assessment'],['P','Synthetic plan']]) {
    await dialog.getByLabel(new RegExp(`^${section} ·`)).fill(value);
  }
  await save(page,'Tạo ghi chú SOAP');
  await page.getByRole('button',{name:'Lưu bản nháp',exact:true}).click();
  await page.getByRole('dialog').getByLabel(/^P ·/).fill('Synthetic corrected plan');
  await save(page,'Lưu bản nháp');
  await page.getByRole('button',{name:'Ký ghi chú',exact:true}).click();
  await save(page,'Ký ghi chú');
  await page.screenshot({path:info.outputPath('p4-signed-soap.png'),fullPage:true});
  await expect(page.getByRole('button',{name:'Tạo ghi chú SOAP',exact:true})).toHaveCount(0);
  await page.getByRole('button',{name:'Tạo bản bổ sung',exact:true}).click();
  await page.getByRole('dialog').getByLabel(/^Lý do/).fill('Synthetic amendment reason');
  await save(page,'Tạo bản bổ sung');
  await page.getByRole('button',{name:'Bỏ bản nháp bổ sung',exact:true}).click();
  await save(page,'Bỏ bản nháp bổ sung');
  await expect(page.locator('.clinical-entry').filter({hasText:'Synthetic corrected plan'})).toHaveCount(1);
  await page.getByRole('tab',{name:'Kiểm tra kết thúc',exact:true}).click();
  await expect(page.getByText('Không yêu cầu theo chính sách cơ sở',{exact:true})).toBeVisible();
  await expect(page.getByText('Đủ điều kiện nội dung. Máy chủ kiểm tra lại khi gửi thao tác.',{exact:true})).toBeVisible();
  await page.screenshot({path:info.outputPath('p4-closure-ready.png'),fullPage:true});
  await page.getByRole('button',{name:'Gửi kiểm tra kết thúc',exact:true}).click(); await save(page,'Gửi kiểm tra kết thúc');
  await page.getByRole('button',{name:'Trả lại để bổ sung',exact:true}).click(); await save(page,'Trả lại để bổ sung');
  await page.getByRole('button',{name:'Gửi kiểm tra kết thúc',exact:true}).click(); await save(page,'Gửi kiểm tra kết thúc');
  await page.getByRole('button',{name:'Kết thúc lượt khám',exact:true}).click();
  dialog = page.getByRole('dialog');
  await dialog.getByLabel(/^Tóm tắt kết thúc/).fill('Synthetic summary');
  await dialog.getByLabel(/^Hướng dẫn sau khám/).fill('Synthetic instructions');
  await dialog.getByLabel(/^Hướng dẫn tái khám/).fill('Synthetic follow-up');
  await save(page,'Kết thúc lượt khám');
  await expect(header).toContainText('Hoàn tất');
  await page.screenshot({path:info.outputPath('p4-completed.png'),fullPage:true});
  await page.getByRole('tab',{name:'Hồ sơ an toàn thuốc',exact:true}).click();
  await expect(page.getByText(/Tra cứu này cần một lượt khám đang mở được phân công/)).toBeVisible();
  const reception = await actor('reception');
  try {
    const response = await call(reception,'reception','POST','/check-ins',{patientId:patient.id,
      doctorId:fixture.actors.doctor,nurseId:fixture.actors.nurse,identityVerified:true});
    expect(response.status()).toBe(201);
    await page.goto('/workspace/longitudinal');
    await selectAssigned(page,patient.fullName);
    await expect(page.getByRole('tab',{name:'Lượt khám trước',exact:true})).toHaveAttribute('aria-selected','true');
    await page.getByRole('table',{name:'Lượt khám trước',exact:true}).getByRole('row')
      .filter({hasText:encounter.code}).getByRole('button').click();
    await expect(page.locator('.prior-visit')).toContainText('Synthetic corrected plan');
    await expect(page.getByRole('button',{name:'Lưu bản nháp',exact:true})).toHaveCount(0);
    await page.screenshot({path:info.outputPath('p4-prior-read-only.png'),fullPage:true});
  } finally {await reception.dispose();}
});

test('nurse profile compares a concurrent creation without losing medications, with mobile VI and EN keyboard tabs',async ({page},info) => {
  test.setTimeout(90_000);
  const {patient,encounter} = await intake('P4 synthetic profile comparison');
  const nurse = await actor('nurse'), manager = await actor('manager');
  try {
    const medResponse = await call(manager,'manager','POST','/medications',{code:'P4-BROWSER',name:'P4 named current medicine',ingredientCode:'ING-P4',unit:'tablet',enabled:true});
    expect(medResponse.status()).toBe(200); const medication = await medResponse.json();
    await login(page,'nurse'); await page.goto('/workspace/medication-profile');
    await selectAssigned(page,patient.fullName);
    await expect(page.getByRole('button',{name:'Bắt đầu khám',exact:true})).toHaveCount(0);
    await page.getByRole('tab',{name:'Hồ sơ an toàn thuốc',exact:true}).click();
    await page.getByRole('button',{name:'Ghi hồ sơ an toàn thuốc',exact:true}).click();
    const dialog = page.getByRole('dialog');
    await expect(dialog.getByRole('combobox',{name:/^Tình trạng dị ứng/})).toHaveValue('UNKNOWN');
    const created = await call(nurse,'nurse','PUT',`/encounters/${encounter.id}/medication-profile`,{
      allergyStatus:'KNOWN_NONE',allergyCodes:[],conditionCodes:['COND1'],currentMedicationIds:[medication.id],version:null});
    expect(created.status()).toBe(200);
    await dialog.getByRole('combobox',{name:/^Tình trạng dị ứng/}).selectOption('RECORDED');
    await dialog.getByLabel(/^Các mã hoạt chất dị ứng/).fill('ING1');
    const stale = page.waitForResponse(response => response.url().endsWith('/medication-profile') && response.request().method()==='PUT');
    await dialog.getByRole('button',{name:'Ghi hồ sơ an toàn thuốc',exact:true}).click();
    expect((await stale).status()).toBe(409);
    await dialog.getByRole('button',{name:/Tải bản mới/}).click();
    await expect(dialog.locator('.reconciliation')).toContainText('COND1');
    await expect(dialog.locator('.reconciliation')).toContainText('P4 named current medicine');
    await dialog.locator('.reconciliation input').check();
    await save(page,'Ghi hồ sơ an toàn thuốc');
    const actual = await call(nurse,'nurse','GET',`/encounters/${encounter.id}/medication-profile`);
    expect(actual.status()).toBe(200);
    const profile = await actual.json();
    expect(profile.conditionCodes).toBe('COND1'); expect(profile.currentMedicationIds).toBe(medication.id);
    await expect(page.getByText('P4 named current medicine',{exact:true})).toBeVisible();
    await page.setViewportSize({width:375,height:812});
    await page.getByRole('combobox',{name:'Ngôn ngữ'}).selectOption('en');
    await expect(page.locator('.encounter-header')).toContainText(`Patient: ${patient.fullName}`);
    await expect(page.locator('.encounter-header')).toContainText('Encounter status:');
    await expect(page.getByRole('tab',{name:'Medication safety profile',exact:true})).toHaveAttribute('aria-selected','true');
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth+1)).toBe(true);
    await page.screenshot({path:info.outputPath('p4-profile-mobile-en.png'),fullPage:true});
    const vitals = page.getByRole('tab',{name:'Vital signs',exact:true});
    await vitals.click(); await vitals.press('ArrowRight');
    const diagnosis = page.getByRole('tab',{name:'Diagnoses',exact:true});
    await expect(diagnosis).toBeFocused(); await expect(diagnosis).toHaveAttribute('aria-selected','false');
    await diagnosis.press('Enter'); await expect(diagnosis).toHaveAttribute('aria-selected','true');
    await page.getByRole('combobox',{name:'Language'}).selectOption('vi');
    // Fault injection removes labels only; real valid IDs and version conflicts remain authoritative.
    const nextMedResponse = await call(manager,'manager','POST','/medications',{code:'P4-BROWSER-NEXT',name:'P4 replacement medicine',ingredientCode:'ING-NEXT',unit:'tablet',enabled:true});
    expect(nextMedResponse.status()).toBe(200); const nextMedication = await nextMedResponse.json();
    await page.route('**/medication-profile',async route => {
      if (route.request().method() !== 'GET') {await route.continue(); return;}
      const response = await route.fetch(); const data = await response.json();
      await route.fulfill({response,json:{...data,currentMedications:[]}});
    });
    await page.goto('/workspace/encounters?id='+encounter.id);
    await page.getByRole('tab',{name:'Hồ sơ an toàn thuốc',exact:true}).click();
    await page.getByRole('button',{name:'Ghi hồ sơ an toàn thuốc',exact:true}).click();
    await dialog.getByLabel(/^Các mã tình trạng chống chỉ định/).fill('COND2');
    const concurrent = await call(nurse,'nurse','PUT','/encounters/'+encounter.id+'/medication-profile',{
      allergyStatus:'RECORDED',allergyCodes:['ING1'],conditionCodes:['COND1'],currentMedicationIds:[nextMedication.id],version:profile.version});
    expect(concurrent.status()).toBe(200);
    const conflict = page.waitForResponse(response => response.url().endsWith('/medication-profile') && response.request().method()==='PUT');
    await dialog.getByRole('button',{name:'Ghi hồ sơ an toàn thuốc',exact:true}).click();
    expect((await conflict).status()).toBe(409);
    await dialog.getByRole('button',{name:/Tải bản mới/}).click();
    const comparison = dialog.locator('.reconciliation');
    await expect(comparison).toContainText('Chưa có thông tin tham chiếu');
    const references = comparison.locator('details'); await expect(references).toHaveCount(2);
    for (const detail of await references.all()) await detail.locator('summary').click();
    await expect(comparison).toContainText(medication.id); await expect(comparison).toContainText(nextMedication.id);
    await comparison.locator('input').check(); await save(page,'Ghi hồ sơ an toàn thuốc');
    const preserved = await (await call(nurse,'nurse','GET','/encounters/'+encounter.id+'/medication-profile')).json();
    expect(preserved.currentMedicationIds).toBe(nextMedication.id);
  } finally {await nurse.dispose(); await manager.dispose();}
});

test('held real SOAP response for patient A never appears under patient B after selection changes',async ({page}) => {
  const a = await intake('P4 delayed patient A'), b = await intake('P4 current patient B');
  const doctor = await actor('doctor');
  try {
    for (const [visit,content] of [[a.encounter,'Private content A'],[b.encounter,'Current content B']] as const) {
      expect((await call(doctor,'doctor','POST',`/encounters/${visit.id}/start`,{version:0})).status()).toBe(200);
      expect((await call(doctor,'doctor','POST',`/encounters/${visit.id}/notes`,{subjective:content,objective:'',assessment:'',plan:''})).status()).toBe(201);
    }
    await login(page); await page.goto(`/workspace/encounters?id=${a.encounter.id}`);
    let release:() => void=() => {}, fetched=false;
    const held = new Promise<void>(resolve => {release=resolve;});
    await page.route(`**${prefix}/encounters/${a.encounter.id}/notes?*`,async route => {
      if (fetched) {await route.continue(); return;}
      const response = await route.fetch(); expect(response.status()).toBe(200); fetched=true;
      await held; await route.fulfill({response});
    });
    await page.getByRole('tab',{name:'Ghi chú SOAP',exact:true}).click();
    await expect.poll(() => fetched).toBe(true);
    try {
      const row = page.getByRole('table',{name:'Lượt khám được phân công'}).getByRole('row').filter({hasText:b.patient.fullName});
      for (let pageIndex=0; !await row.count() && pageIndex<5; pageIndex++) {
        const next = page.locator('.resource-panel > .pagination').getByRole('button',{name:'Trang sau',exact:true});
        await expect(next).toBeEnabled();
        const loaded = page.waitForResponse(response => response.url().includes('/queue?'));
        await next.click(); await loaded;
        await expect(page.locator('.resource-panel .loading')).toHaveCount(0);
      }
      await row.getByRole('button').click();
      await expect(page.locator('.encounter-header')).toContainText(b.patient.fullName);
      release();
      await page.getByRole('tab',{name:'Ghi chú SOAP',exact:true}).click();
      await expect(page.locator('.clinical-entry')).toContainText('Current content B');
      await expect(page.locator('body')).not.toContainText('Private content A');
    } finally {release();}
  } finally {await doctor.dispose();}
});
