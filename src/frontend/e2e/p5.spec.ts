import {test,expect,request,type APIRequestContext,type Page,type Locator} from '@playwright/test';
import {readFileSync,writeFileSync,renameSync} from 'node:fs';
import {resolve,dirname} from 'node:path';

const fixture = JSON.parse(readFileSync(process.env.MEDORA_BROWSER_FIXTURE!,'utf8'));
const prefix = `/api/facilities/${fixture.facilityId}`;

async function privateUpload(api:APIRequestContext,name:string,encounter:string,filename='Synthetic note.txt',order?:string) {
  const csrf = await (await api.get('/api/auth/csrf')).json();
  return api.post(`${prefix}/encounters/${encounter}/attachments${order ? `?orderId=${order}` : ''}`,{
    headers:{[csrf.headerName]:csrf.token,'X-Medora-Actor':fixture.actors[name],'X-Medora-Facility':fixture.facilityId},
    multipart:{file:{name:filename,mimeType:'text/plain',buffer:Buffer.from('Synthetic private evidence')}}});
}

test('P5D named clinical upload, safe download name and accountable archive',async ({page},info)=>{
  test.setTimeout(90_000); await page.setViewportSize({width:1920,height:1080});
  const data=await procedureSetup('P5D clinical'); await login(page); await page.goto('/workspace/attachments');
  await page.getByRole('button',{name:'Tải tệp lên',exact:true}).click();
  const dialog=page.getByRole('dialog'); await dialog.locator('input[type=search]').fill(data.patient.fullName);
  await choose(dialog.getByRole('combobox',{name:/^Lượt khám/}),data.patient.fullName);
  await dialog.getByRole('button',{name:'Tải tệp lên',exact:true}).click();
  await expect(dialog.getByText('Vui lòng nhập hoặc xác nhận trường này.',{exact:true})).toBeVisible();
  const filename='Kết quả; "khám"';
  // Playwright's payload helper supplies a default MIME; create the actual empty-type browser File explicitly.
  await dialog.locator('input[type=file]').evaluate((element,name)=>{
    const transfer=new DataTransfer(); transfer.items.add(new File(['Synthetic private evidence'],name,{type:''}));
    (element as HTMLInputElement).files=transfer.files;
    element.dispatchEvent(new Event('change',{bubbles:true}));
  },filename);
  expect(await dialog.locator('input[type=file]').evaluate(element=>(element as HTMLInputElement).files?.[0].type)).toBe('');
  const saved=page.waitForResponse(response=>response.request().method()==='POST' && response.url().endsWith(`/encounters/${data.encounter.id}/attachments`));
  await submit(page,'Tải tệp lên'); expect((await saved).status()).toBe(200); const file=await (await saved).json();
  // Browser multipart escapes quotation marks in its filename parameter; use the server's authorized metadata.
  expect(file.filename).toBe('Kết quả; %22khám%22');
  const row=page.getByRole('row').filter({hasText:file.filename}); await expect(row).toContainText(data.patient.fullName);
  await expect(row).not.toContainText(/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i);
  await info.attach('P5D-named-private-list',{body:await page.screenshot(),contentType:'image/png'});
  await page.goto(`/workspace/attachments?id=${file.id}`);
  await page.getByRole('button',{name:'Tải tệp có kiểm tra quyền',exact:true}).click();
  const downloaded=page.waitForEvent('download'); await submit(page,'Tải tệp có kiểm tra quyền');
  const download=await downloaded; expect(download.suggestedFilename()).toBe('Kết quả_ %22khám%22.txt');
  const path=await download.path(); expect(readFileSync(path!,'utf8')).toBe('Synthetic private evidence');
  await page.getByRole('button',{name:'Lưu trữ tệp',exact:true}).click();
  await page.getByRole('dialog').getByRole('textbox',{name:/^Lý do/}).fill('Synthetic superseded file');
  await submit(page,'Lưu trữ tệp');
  await expect(page.getByRole('button',{name:'Tải tệp có kiểm tra quyền',exact:true})).toHaveCount(0);
  await expect(page.getByRole('button',{name:'Lưu trữ tệp',exact:true})).toHaveCount(0);
  await expect(page.locator('.detail-panel')).toContainText('Synthetic superseded file');
  await info.attach('P5D-archived-metadata',{body:await page.locator('.detail-panel').screenshot(),contentType:'image/png'});
});

test('P5D rejected files stay editable and do not send an automatic retry',async ({page},info)=>{
  const data=await procedureSetup('P5D validation'); await login(page);
  await page.goto(`/workspace/encounters?id=${data.encounter.id}`); await page.getByRole('tab',{name:'Tệp đính kèm',exact:true}).click();
  await page.getByRole('button',{name:'Tải tệp lên',exact:true}).click(); const dialog=page.getByRole('dialog');
  let requests=0; page.on('request',req=>{if(req.method()==='POST' && req.url().includes(`/encounters/${data.encounter.id}/attachments`))requests++;});
  for(const [name,mimeType,buffer,feedback] of [
    ['empty.txt','text/plain',Buffer.alloc(0),'Chọn một tệp từ 1 byte đến 10 MiB.'],
    ['large.txt','text/plain',Buffer.alloc(10*1024*1024+1),'Chọn một tệp từ 1 byte đến 10 MiB.'],
    ['evil.svg','image/svg+xml',Buffer.from('<svg/>'),'Nội dung tệp không khớp định dạng được hỗ trợ.'],
  ] as const) {
    await dialog.locator('input[type=file]').setInputFiles({name,mimeType,buffer});
    await dialog.getByRole('button',{name:'Tải tệp lên',exact:true}).click(); await expect(dialog).toContainText(feedback);
  }
  expect(requests).toBe(0);
  await dialog.locator('input[type=file]').setInputFiles({name:'fake.pdf',mimeType:'application/pdf',buffer:Buffer.from('<html>Synthetic</html>')});
  const rejected=page.waitForResponse(response=>response.url().endsWith(`/encounters/${data.encounter.id}/attachments`) && response.request().method()==='POST');
  await dialog.getByRole('button',{name:'Tải tệp lên',exact:true}).click(); expect((await rejected).status()).toBe(422);
  await expect(dialog).toContainText('Nội dung tệp không khớp định dạng được hỗ trợ.'); expect(requests).toBe(1);
  await expect(dialog.getByRole('button',{name:'Tải tệp lên',exact:true})).toBeEnabled();
  await info.attach('P5D-real-content422',{body:await page.screenshot(),contentType:'image/png'});
  await dialog.locator('input[type=file]').setInputFiles({name:'correct.txt',mimeType:'text/plain',buffer:Buffer.from('Synthetic corrected content')});
  await submit(page,'Tải tệp lên'); expect(requests).toBe(2);
});

test('P5D technical upload fixes its assigned context and unassigned403 preserves session',async ({page},info)=>{
  const data=await procedureSetup('P5D technical'); const order=await apiAllocate(data,await apiOrder(data));
  await login(page,'tech'); await openOrder(page,order,true);
  await page.getByRole('button',{name:'Tải tệp cho chỉ định',exact:true}).click(); const dialog=page.getByRole('dialog');
  await expect(dialog.locator('.form-fields select')).toHaveCount(0); await expect(dialog.locator('input[type=text]')).toHaveCount(0);
  await dialog.locator('input[type=file]').setInputFiles({name:'Synthetic technician result.txt',mimeType:'text/plain',buffer:Buffer.from('Synthetic result evidence')});
  const saved=page.waitForResponse(response=>response.request().method()==='POST' && response.url().includes(`/encounters/${data.encounter.id}/attachments?orderId=${order.id}`));
  await submit(page,'Tải tệp cho chỉ định'); expect((await saved).status()).toBe(200); const file=await (await saved).json();
  expect(file.orderId).toBe(order.id); expect(file.encounterId).toBe(data.encounter.id);
  const tech=await actor('tech');
  try {const missing=await privateUpload(tech,'tech',data.encounter.id); expect(missing.status()).toBe(403); expect((await missing.json()).error).toBe('ORDER_ATTACHMENT_REQUIRED');}
  finally {await tech.dispose();}
  await page.getByRole('button',{name:'Đăng xuất',exact:true}).click(); await login(page,'othertech');
  await page.goto(`/workspace/attachments?id=${file.id}`);
  await expect(page.getByText(/Tệp hoặc lượt khám này không được phân công/)).toBeVisible();
  await expect(page.getByRole('button',{name:'Đăng xuất',exact:true})).toBeVisible();
  await page.getByText(/Tệp hoặc lượt khám này không được phân công/).scrollIntoViewIfNeeded();
  await expect(page.getByText(/Tệp hoặc lượt khám này không được phân công/)).toBeInViewport();
  await info.attach('P5D-real-unassigned403',{body:await page.screenshot(),contentType:'image/png'});
  // Release this synthetic order through the real workflow before the next case uses the shared technician.
  const doctor=await actor('doctor');
  try {expect((await call(doctor,'doctor','POST',`/orders/${order.id}/actions`,{
    version:order.version,action:'CANCEL',reason:'Synthetic technical upload case finished'},`p5d-release-${order.id}`)).status()).toBe(200);}
  finally {await doctor.dispose();}
});

test('P5D stale archive reload disables the now forbidden action',async ({page},info)=>{
  const data=await procedureSetup('P5D stale'); const doctor=await actor('doctor');
  try {
    const uploaded=await privateUpload(doctor,'doctor',data.encounter.id); expect(uploaded.status()).toBe(200); const file=await uploaded.json();
    await login(page); await page.goto(`/workspace/attachments?id=${file.id}`);
    await page.getByRole('button',{name:'Lưu trữ tệp',exact:true}).click(); const dialog=page.getByRole('dialog');
    await dialog.getByRole('textbox',{name:/^Lý do/}).fill('Synthetic stale archive');
    expect((await call(doctor,'doctor','POST',`/attachments/${file.id}/archive`,{version:0,reason:'Synthetic concurrent archive'})).status()).toBe(200);
    await dialog.locator('.confirmation input').check(); await dialog.getByRole('button',{name:'Lưu trữ tệp',exact:true}).click();
    await expect(dialog).toContainText('Tệp đã được lưu trữ.');
    await dialog.getByRole('button',{name:'Tải bản mới, giữ nội dung đang nhập',exact:true}).click();
    await expect(dialog).toContainText('Bản ghi không còn cho phép thao tác này.');
    await expect(dialog.getByRole('button',{name:'Lưu trữ tệp',exact:true})).toBeDisabled();
    await info.attach('P5D-stale-archive-blocked',{body:await page.screenshot(),contentType:'image/png'});
  } finally {await doctor.dispose();}
});

test('P5D closed clinical workbench keeps authorized download and blocks writes',async ({page},info)=>{
  test.setTimeout(90_000);
  await page.setViewportSize({width:1920,height:1080});
  const data=await procedureSetup('P5D closed'); const doctor=await actor('doctor');
  try {expect((await privateUpload(doctor,'doctor',data.encounter.id)).status()).toBe(200);} finally {await doctor.dispose();}
  await completeEncounter(data.encounter.id); await login(page);
  await page.goto(`/workspace/encounters?id=${data.encounter.id}`); await page.getByRole('tab',{name:'Tệp đính kèm',exact:true}).click();
  await expect(page.getByRole('button',{name:'Tải tệp lên',exact:true})).toHaveCount(0);
  await expect(page.getByRole('button',{name:'Lưu trữ tệp',exact:true})).toHaveCount(0);
  await page.getByRole('button',{name:'Tải tệp có kiểm tra quyền',exact:true}).click();
  const downloaded=page.waitForEvent('download'); await submit(page,'Tải tệp có kiểm tra quyền');
  expect((await downloaded).suggestedFilename()).toBe('Synthetic note.txt');
  await info.attach('P5D-closed-authorized-history',{body:await page.locator('.detail-panel').screenshot(),contentType:'image/png'});
});

test('P5D actual private blob corruption and missing file return503 without download',async ({page},info)=>{
  const data=await procedureSetup('P5D storage'); const doctor=await actor('doctor');
  let file;
  try {const uploaded=await privateUpload(doctor,'doctor',data.encounter.id); expect(uploaded.status()).toBe(200); file=await uploaded.json();}
  finally {await doctor.dispose();}
  expect(file.id).toMatch(/^[a-f0-9-]{36}$/);
  const root=resolve(fixture.storagePath),object=resolve(root,`${file.id}.blob`); expect(dirname(object)).toBe(root);
  const original=readFileSync(object); expect(original.toString()).toBe('Synthetic private evidence');
  await login(page); await page.goto(`/workspace/attachments?id=${file.id}`);
  await page.getByRole('button',{name:'Tải tệp có kiểm tra quyền',exact:true}).click(); const dialog=page.getByRole('dialog');
  let downloads=0; page.on('download',()=>downloads++);
  try {
    writeFileSync(object,'Synthetic corrupted content');
    const corrupt=page.waitForResponse(response=>response.url().endsWith(`/attachments/${file.id}/download`));
    await dialog.getByRole('button',{name:'Tải tệp có kiểm tra quyền',exact:true}).click(); expect((await corrupt).status()).toBe(503);
    await expect(dialog).toContainText('Không thể truy cập tệp riêng tư.');
    await expect(dialog.getByRole('button',{name:'Tải tệp có kiểm tra quyền',exact:true})).toBeEnabled();
    await info.attach('P5D-real-corrupt-storage503',{body:await page.screenshot(),contentType:'image/png'});
    writeFileSync(object,original); const hidden=object+'.p5d-hidden'; renameSync(object,hidden);
    try {
      const missing=page.waitForResponse(response=>response.url().endsWith(`/attachments/${file.id}/download`));
      await dialog.getByRole('button',{name:'Tải tệp có kiểm tra quyền',exact:true}).click(); expect((await missing).status()).toBe(503);
    } finally {renameSync(hidden,object);}
  } finally {writeFileSync(object,original);}
  expect(downloads).toBe(0);
  const downloaded=page.waitForEvent('download'); await submit(page,'Tải tệp có kiểm tra quyền'); await downloaded;
});

async function actor(name:string) {
  const api = await request.newContext({baseURL:fixture.apiOrigin});
  const csrf = await (await api.get('/api/auth/csrf')).json();
  expect((await api.post('/api/auth/login',{form:{username:`qa.${name}`,password:fixture.password},
    headers:{[csrf.headerName]:csrf.token}})).status()).toBe(204);
  return api;
}
async function call(api:APIRequestContext,name:string,method:string,path:string,data?:unknown,key?:string) {
  const csrf = await (await api.get('/api/auth/csrf')).json();
  return api.fetch(prefix+path,{method,data,headers:{[csrf.headerName]:csrf.token,
    'X-Medora-Actor':fixture.actors[name],'X-Medora-Facility':fixture.facilityId,...(key ? {'Idempotency-Key':key} : {})}});
}
async function arrange(title:string) {
  const reception = await actor('reception'), doctor = await actor('doctor'), manager = await actor('manager');
  try {
    const name = `${title} ${Date.now()}`;
    const created = await call(reception,'reception','POST','/patients',{fullName:name,dateOfBirth:'2000-01-02',sex:'UNKNOWN'});
    expect(created.status()).toBe(201); const patient = await created.json();
    const checked = await call(reception,'reception','POST','/check-ins',{patientId:patient.id,
      doctorId:fixture.actors.doctor,nurseId:fixture.actors.nurse,identityVerified:true});
    expect(checked.status()).toBe(201); let encounter = await checked.json();
    const started = await call(doctor,'doctor','POST',`/encounters/${encounter.id}/start`,{version:encounter.version});
    expect(started.status()).toBe(200); encounter = await started.json();
    const medicationResponse = await call(manager,'manager','POST','/medications',{
      code:`P5-${Date.now()}`,name:`Thuốc thử ${name}`,ingredientCode:'P5ING',unit:'tablet',enabled:true});
    expect(medicationResponse.status()).toBe(200); const medication = await medicationResponse.json();
    const previous = await call(manager,'manager','GET','/medication-policy');
    expect([200,404]).toContain(previous.status());
    const policy = previous.status()===200 ? await previous.json() : {};
    expect((await call(manager,'manager','PUT','/medication-policy',{source:'Synthetic P5 reviewed source',
      dataVersion:'p5-browser',enabled:true,...(policy.version!==undefined ? {version:policy.version} : {})})).status()).toBe(200);
    expect((await call(doctor,'doctor','PUT',`/encounters/${encounter.id}/medication-profile`,{
      allergyStatus:'KNOWN_NONE',allergyCodes:[],conditionCodes:[],currentMedicationIds:[]})).status()).toBe(200);
    return {patient,encounter,medication};
  } finally {await reception.dispose(); await doctor.dispose(); await manager.dispose();}
}
async function completeEncounter(encounterId:string) {
  const doctor = await actor('doctor'), nurse = await actor('nurse');
  try {
    expect((await call(doctor,'doctor','POST',`/encounters/${encounterId}/diagnoses`,{code:'DEMO-001',symptoms:'Synthetic symptoms'})).status()).toBe(201);
    expect((await call(nurse,'nurse','POST',`/encounters/${encounterId}/vitals`,{pulseBpm:70,measuredAt:new Date(Date.now()-1000).toISOString(),verified:true})).status()).toBe(201);
    const created = await call(doctor,'doctor','POST',`/encounters/${encounterId}/notes`,{
      subjective:'Synthetic S',objective:'Synthetic O',assessment:'Synthetic A',plan:'Synthetic P'});
    expect(created.status()).toBe(201); const note = await created.json();
    expect((await call(doctor,'doctor','POST',`/encounters/${encounterId}/notes/${note.id}/sign`,{version:note.version})).status()).toBe(200);
    const current = await (await call(doctor,'doctor','GET',`/encounters/${encounterId}`)).json();
    const waiting = await call(doctor,'doctor','POST',`/encounters/${encounterId}/submit-for-closure`,{version:current.version});
    expect(waiting.status()).toBe(200);
    expect((await call(doctor,'doctor','POST',`/encounters/${encounterId}/complete`,{
      version:(await waiting.json()).version,summary:'Synthetic summary',instructions:'Synthetic instructions',followUp:'Synthetic follow-up'})).status()).toBe(200);
  } finally {await doctor.dispose(); await nurse.dispose();}
}

async function revokeDoctor() {
  const admin = await actor('admin');
  try {
    const path = `/api/admin/facilities/${fixture.facilityId}/accounts`;
    const headers = {'X-Medora-Actor':fixture.actors.admin,'X-Medora-Facility':fixture.facilityId};
    const accounts = await (await admin.get(path,{headers})).json();
    const account = accounts.items.find((item:{id:string}) => item.id===fixture.actors.doctor);
    const csrf = await (await admin.get('/api/auth/csrf')).json();
    expect((await admin.post(`${path}/${account.id}/revoke-sessions`,{data:{version:account.version},
      headers:{...headers,[csrf.headerName]:csrf.token}})).status()).toBe(200);
  } finally {await admin.dispose();}
}

async function login(page:Page,name='doctor',navigate=true) {
  if (navigate) await page.goto('/');
  await page.getByLabel('Tên đăng nhập',{exact:true}).fill(`qa.${name}`);
  await page.getByLabel('Mật khẩu',{exact:true}).fill(fixture.password);
  await page.getByRole('button',{name:'Đăng nhập',exact:true}).click();
  await expect(page.getByRole('button',{name:'Đăng xuất'})).toBeVisible();
}
async function choose(select:Locator,label:string) {
  const option = select.locator('option').filter({hasText:label});
  await expect(option).toHaveCount(1);
  await select.selectOption((await option.getAttribute('value'))!);
}
async function fillItem(dialog:Locator,medication:{id:string;name:string}) {
  await dialog.getByRole('button',{name:'Thêm dòng',exact:true}).click();
  const row = dialog.locator('.array-row');
  await row.locator('input[type=search]').fill(medication.name);
  await choose(row.getByRole('combobox'),medication.name);
  await row.getByLabel('Liều dùng',{exact:false}).fill('Synthetic dose');
  await row.getByLabel('Đường dùng',{exact:false}).fill('Synthetic route');
  await row.getByLabel('Tần suất',{exact:false}).fill('Synthetic frequency');
  await row.getByLabel('Số ngày',{exact:false}).fill('2');
  await row.getByLabel('Số lượng',{exact:false}).fill('4');
  await row.getByLabel('Hướng dẫn sử dụng',{exact:false}).fill('Synthetic instructions');
}
async function submit(page:Page,label:string) {
  const dialog = page.getByRole('dialog');
  const confirm = dialog.locator('.confirmation input');
  if (await confirm.count()) await confirm.check();
  await dialog.getByRole('button',{name:label,exact:true}).click();
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toBeVisible();
  await dialog.getByRole('button',{name:'Đóng',exact:true}).click();
}
async function createDraft(page:Page,data:Awaited<ReturnType<typeof arrange>>,contextual=false) {
  await page.goto(contextual ? `/workspace/encounters?id=${data.encounter.id}` : '/workspace/prescriptions');
  if (contextual) await page.getByRole('tab',{name:'Đơn thuốc',exact:true}).click();
  if (!contextual) await expect(page.getByRole('button',{name:'Bộ lọc',exact:true})).toHaveAttribute('aria-expanded','false');
  await page.getByRole('button',{name:'Tạo nháp đơn thuốc',exact:true}).click();
  const dialog = page.getByRole('dialog');
  if (!contextual) {
    await dialog.locator('input[type=search]').fill(data.patient.fullName);
    await choose(dialog.getByRole('combobox',{name:/^Lượt khám/}),data.patient.fullName);
  }
  await fillItem(dialog,data.medication);
  const saved = page.waitForResponse(response => response.url().endsWith(`/encounters/${data.encounter.id}/prescriptions`)
    && response.request().method()==='POST');
  await submit(page,'Tạo nháp đơn thuốc');
  expect((await saved).status()).toBe(200);
  const prescription = await (await saved).json();
  if (contextual) await page.goto('/workspace/prescriptions');
  const resultRow = page.getByRole('row').filter({hasText:prescription.code});
  await expect(resultRow).not.toContainText(/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i);
  await expect(resultRow.getByRole('link',{name:prescription.code,exact:true})).toBeVisible();
  await expect(resultRow.getByRole('link',{name:data.encounter.code,exact:true})).toBeVisible();
  await resultRow.getByRole('button').click();
  return prescription;
}

async function issueFixturePrescription(doctor:APIRequestContext,prescription:{id:string;version:number},pharmacistId=fixture.actors.pharm) {
  const safety = await (await call(doctor,'doctor','GET',`/prescriptions/${prescription.id}/safety`)).json();
  const response = await call(doctor,'doctor','POST',`/prescriptions/${prescription.id}/issue`,{
    version:prescription.version,pharmacistId,safetyRevision:safety.safetyRevision,
    acknowledgedWarnings:safety.warnings.map((warning:{id:string}) => warning.id)},`p5b-issue-${prescription.id}`);
  expect(response.status()).toBe(200);
  return response.json();
}

async function procedureSetup(title:string) {
  const reception=await actor('reception'),doctor=await actor('doctor'),admin=await actor('admin');
  try {
    const suffix=String(Date.now());
    const patientResponse=await call(reception,'reception','POST','/patients',{
      fullName:`${title} Nguyễn ${suffix}`,dateOfBirth:'2001-02-03',sex:'UNKNOWN'});
    expect(patientResponse.status()).toBe(201); const patient=await patientResponse.json();
    const checked=await call(reception,'reception','POST','/check-ins',{patientId:patient.id,
      doctorId:fixture.actors.doctor,nurseId:fixture.actors.nurse,identityVerified:true});
    expect(checked.status()).toBe(201); let encounter=await checked.json();
    const started=await call(doctor,'doctor','POST',`/encounters/${encounter.id}/start`,{version:encounter.version});
    expect(started.status()).toBe(200); encounter=await started.json();
    const roomResponse=await call(admin,'admin','POST','/rooms',{code:`PC-${suffix}`,name:`Phòng kỹ thuật ${suffix}`,
      roomType:'LAB',equipment:'',enabled:true});
    expect(roomResponse.status()).toBe(201); const room=await roomResponse.json();
    const serviceResponse=await call(admin,'admin','POST','/services',{code:`SC-${suffix}`,name:`Xét nghiệm ${suffix}`,
      durationMinutes:20,bufferMinutes:5,enabled:true});
    expect(serviceResponse.status()).toBe(201); const service=await serviceResponse.json();
    expect((await call(admin,'admin','POST','/provider-services',{providerId:fixture.actors.tech,serviceId:service.id})).status()).toBe(204);
    return {patient,encounter,service,room};
  } finally {await reception.dispose();await doctor.dispose();await admin.dispose();}
}
type ProcedureSetup=Awaited<ReturnType<typeof procedureSetup>>;
async function apiOrder(data:ProcedureSetup) {
  const doctor=await actor('doctor');
  try {
    const response=await call(doctor,'doctor','POST',`/encounters/${data.encounter.id}/orders`,{
      serviceId:data.service.id,reason:'Synthetic request',priority:'ROUTINE',preparation:'',required:true,kind:'LAB'},`create-${crypto.randomUUID()}`);
    expect(response.status()).toBe(200); return await response.json();
  } finally {await doctor.dispose();}
}
async function apiAllocate(data:ProcedureSetup,order:{id:string;version:number},startsAt=new Date(Date.now()-1000).toISOString()) {
  const doctor=await actor('doctor');
  try {
    const response=await call(doctor,'doctor','PUT',`/orders/${order.id}/allocation`,{version:order.version,
      staffId:fixture.actors.tech,roomId:data.room.id,startsAt,reason:'Synthetic allocation'},`allocate-${order.id}-${order.version}`);
    expect(response.status()).toBe(200); return await response.json();
  } finally {await doctor.dispose();}
}
async function openOrder(page:Page,order:{id:string},technical=false) {
  await page.goto(`/workspace/${technical?'procedure-queue':'procedures'}?id=${order.id}`);
  await expect(page.locator('.detail-panel .record-details').first()).toBeVisible();
}
const localMinute=(instant:Date)=>new Intl.DateTimeFormat('en-GB',{timeZone:'Asia/Ho_Chi_Minh',
  day:'2-digit',month:'2-digit',year:'numeric',hour:'2-digit',minute:'2-digit',hourCycle:'h23'}).format(instant).replace(',','');

test('P5C named private selectors, contextual create, allocation and history',async ({page},info)=>{
  test.setTimeout(90_000);
  await page.setViewportSize({width:1920,height:1080});
  const data=await procedureSetup('P5C named'); await login(page);
  await page.goto('/workspace/procedures');
  await expect(page.getByRole('button',{name:'Bộ lọc',exact:true})).toHaveAttribute('aria-expanded','false');
  await page.getByRole('button',{name:'Tạo chỉ định',exact:true}).click();
  const dialog=page.getByRole('dialog');
  await dialog.locator('input[type=search]').first().fill(data.patient.fullName);
  await choose(dialog.getByRole('combobox',{name:/^Lượt khám/}),data.patient.fullName);
  expect(page.url()).not.toContain('Nguy');
  await dialog.locator('input[type=search]').nth(1).fill(data.service.name);
  await choose(dialog.getByRole('combobox',{name:/^Dịch vụ/}),data.service.name);
  await dialog.getByLabel('Lý do chỉ định',{exact:false}).fill('Synthetic named request');
  const createdResponse=page.waitForResponse(r=>r.url().endsWith(`/encounters/${data.encounter.id}/orders`)&&r.request().method()==='POST');
  await submit(page,'Tạo chỉ định'); const created=await (await createdResponse).json();
  expect(created.status).toBe('PENDING_ALLOCATION');
  const row=page.getByRole('row').filter({hasText:created.code});
  await expect(row).toContainText(data.patient.fullName);
  await expect(row).toContainText(data.service.name);
  await expect(row).not.toContainText(created.id);
  await row.getByRole('link',{name:created.code,exact:true}).click();
  await page.getByRole('button',{name:'Phân lịch / đổi lịch',exact:true}).click();
  await choose(dialog.getByRole('combobox',{name:/^Nhân sự thực hiện/}),'Synthetic tech');
  await dialog.locator('input[type=search]').nth(1).fill(data.room.name);
  await choose(dialog.getByRole('combobox',{name:/^Phòng thực hiện/}),data.room.name);
  await dialog.getByLabel('Thời điểm bắt đầu',{exact:false}).fill(localMinute(new Date(Date.now()+3600000)));
  await dialog.getByLabel('Lý do phân lịch / đổi lịch',{exact:false}).fill('Synthetic named allocation');
  await submit(page,'Phân lịch / đổi lịch');
  await info.attach('P5C-named-allocation',{body:await page.screenshot({fullPage:true}),contentType:'image/png'});
  await page.goto(`/workspace/encounters?id=${data.encounter.id}`);
  await page.getByRole('tab',{name:'Chỉ định',exact:true}).click();
  await page.getByRole('button',{name:'Tạo chỉ định',exact:true}).click();
  await expect(dialog.getByRole('combobox',{name:/^Lượt khám/})).toHaveCount(0);
  await choose(dialog.getByRole('combobox',{name:/^Dịch vụ/}),data.service.name);
  await dialog.getByLabel('Lý do chỉ định',{exact:false}).fill('Synthetic contextual order');
  await submit(page,'Tạo chỉ định');
  await expect(page.locator('.encounter-header')).toContainText('Chờ dịch vụ');
  await info.attach('P5C-contextual-order',{body:await page.screenshot({fullPage:true}),contentType:'image/png'});
});

test('P5C technician execution, delay, not-performed, complete and doctor review',async ({page},info)=>{
  test.setTimeout(90_000);
  await page.setViewportSize({width:1920,height:1080});
  const data=await procedureSetup('P5C execution'); let order=await apiAllocate(data,await apiOrder(data));
  await login(page,'tech'); await openOrder(page,order,true);
  await expect(page.getByRole('button',{name:'Hủy chỉ định',exact:true})).toHaveCount(0);
  await expect(page.locator('.detail-panel')).toContainText(data.room.name);
  await page.getByRole('button',{name:'Hoãn thực hiện',exact:true}).click();
  const dialog=page.getByRole('dialog');
  await dialog.getByRole('button',{name:'Hoãn thực hiện',exact:true}).click();
  await expect(dialog.locator('.field-error')).toContainText('Vui lòng nhập');
  await info.attach('P5C-delay-reason-required',{body:await page.screenshot(),contentType:'image/png'});
  await dialog.getByLabel('Lý do hoãn',{exact:false}).fill('Synthetic delay'); await submit(page,'Hoãn thực hiện');
  const doctor=await actor('doctor');
  try {order=await (await call(doctor,'doctor','GET',`/orders/${order.id}`)).json();} finally {await doctor.dispose();}
  order=await apiAllocate(data,order);
  await openOrder(page,order,true);
  await page.getByRole('button',{name:'Bắt đầu thực hiện',exact:true}).click(); await submit(page,'Bắt đầu thực hiện');
  await page.getByRole('button',{name:'Ghi nhận không thực hiện',exact:true}).click();
  await dialog.locator('.confirmation input').check();
  await dialog.getByRole('button',{name:'Ghi nhận không thực hiện',exact:true}).click();
  await expect(dialog.locator('.field-error')).toContainText('Vui lòng nhập');
  await dialog.getByLabel('Lý do không thực hiện',{exact:false}).fill('Synthetic unavailable procedure');
  await submit(page,'Ghi nhận không thực hiện');
  await expect(page.getByRole('button',{name:'Ghi kết quả và hoàn tất',exact:true})).toHaveCount(0);
  await info.attach('P5C-not-performed',{body:await page.screenshot({fullPage:true}),contentType:'image/png'});
  const second=await apiAllocate(data,await apiOrder(data)); await openOrder(page,second,true);
  await page.getByRole('button',{name:'Bắt đầu thực hiện',exact:true}).click(); await submit(page,'Bắt đầu thực hiện');
  await page.getByRole('button',{name:'Ghi kết quả và hoàn tất',exact:true}).click();
  await dialog.locator('.confirmation input').check();
  await dialog.getByRole('button',{name:'Ghi kết quả và hoàn tất',exact:true}).click();
  await expect(dialog.locator('.field-error')).toContainText('Vui lòng nhập');
  await info.attach('P5C-complete-result-required',{body:await page.screenshot(),contentType:'image/png'});
  await dialog.getByLabel('Kết quả thực hiện',{exact:false}).fill('Synthetic completed result'); await submit(page,'Ghi kết quả và hoàn tất');
  await page.locator('.view-section').filter({has:page.getByRole('heading',{name:'Lịch sử thực hiện',exact:true})})
    .getByRole('button',{name:'Xem thông tin',exact:true}).click();
  await expect(page.locator('.detail-views')).toContainText('Synthetic tech');
  await info.attach('P5C-completed-history',{body:await page.screenshot({fullPage:true}),contentType:'image/png'});
  await page.getByRole('button',{name:'Đăng xuất',exact:true}).click(); await login(page);
  for(const id of [order.id,second.id]) {
    await openOrder(page,{id}); await page.getByRole('button',{name:'Xác nhận đã xem kết quả',exact:true}).click();
    await dialog.getByRole('textbox',{name:/^Lý do/}).fill('Synthetic result reviewed'); await submit(page,'Xác nhận đã xem kết quả');
  }
  await expect(page.locator('.record-details > div').filter({has:page.getByText('Bác sĩ xem lại',{exact:true})})).toContainText('Synthetic doctor');
  await completeEncounter(data.encounter.id);
  await info.attach('P5C-doctor-reviewed',{body:await page.screenshot({fullPage:true}),contentType:'image/png'});
});

test('P5C real assignment403, outside-slot and stale-state recovery',async ({page},info)=>{
  const data=await procedureSetup('P5C denial'); const order=await apiAllocate(data,await apiOrder(data),new Date(Date.now()+10800000).toISOString());
  await login(page,'othertech'); await page.goto(`/workspace/procedure-queue?id=${order.id}`);
  await expect(page.getByText(/Chỉ định hoặc lượt khám này không được phân công/)).toBeVisible();
  await page.getByText(/Chỉ định hoặc lượt khám này không được phân công/).scrollIntoViewIfNeeded();
  await expect(page.getByRole('button',{name:'Đăng xuất',exact:true})).toBeVisible();
  await info.attach('P5C-real-unassigned403',{body:await page.screenshot(),contentType:'image/png'});
  await page.getByRole('button',{name:'Đăng xuất',exact:true}).click(); await login(page,'tech'); await openOrder(page,order,true);
  await page.getByRole('button',{name:'Bắt đầu thực hiện',exact:true}).click();
  const dialog=page.getByRole('dialog'); await dialog.getByRole('button',{name:'Bắt đầu thực hiện',exact:true}).click();
  await expect(dialog).toContainText('Không thể bắt đầu ngoài khung giờ phân lịch');
  await info.attach('P5C-real-outside-slot409',{body:await page.screenshot(),contentType:'image/png'});
  const doctor=await actor('doctor');
  try {expect((await call(doctor,'doctor','POST',`/orders/${order.id}/actions`,{version:order.version,action:'CANCEL',reason:'Synthetic cancel while dialog open'},`cancel-${order.id}`)).status()).toBe(200);}
  finally {await doctor.dispose();}
  await dialog.getByRole('button',{name:'Bắt đầu thực hiện',exact:true}).click();
  await expect(dialog).toContainText('Dữ liệu đã được cập nhật ở nơi khác');
  await info.attach('P5C-real-stale409',{body:await page.screenshot(),contentType:'image/png'});
  await dialog.getByRole('button',{name:'Tải bản mới, giữ nội dung đang nhập',exact:true}).click();
  await expect(dialog).toContainText('Chỉ định không còn cho phép thao tác này');
  await expect(dialog.getByRole('button',{name:'Bắt đầu thực hiện',exact:true})).toBeDisabled();
  await info.attach('P5C-canceled-action-blocked',{body:await page.screenshot(),contentType:'image/png'});
});

test('P5C empty work, private no-results filters and list/dropdown retry',async ({page},info)=>{
  await login(page,'othertech'); await page.goto('/workspace/procedure-queue');
  await expect(page.locator('.resource-panel')).toContainText('Chưa có dữ liệu');
  await info.attach('P5C-empty-assignment',{body:await page.screenshot(),contentType:'image/png'});
  await page.getByRole('button',{name:'Bộ lọc',exact:true}).click();
  await page.getByLabel('Tìm chỉ định',{exact:false}).fill('No synthetic procedure');
  await page.getByRole('button',{name:'Áp dụng bộ lọc',exact:true}).click();
  await expect(page.locator('.resource-panel')).toContainText('Chưa có dữ liệu'); expect(page.url()).not.toContain('synthetic');
  await page.getByRole('button',{name:'Bộ lọc',exact:true}).click();
  await expect(page.getByLabel('Tìm chỉ định',{exact:false})).toHaveValue('No synthetic procedure');
  await info.attach('P5C-no-search-results',{body:await page.screenshot(),contentType:'image/png'});
  await page.getByRole('button',{name:'Bộ lọc',exact:true}).click();
  let fail=true; await page.route('**/procedure-queue/search',route=>fail?route.abort('failed'):route.continue());
  await page.getByRole('button',{name:'Tải lại',exact:true}).click();
  await expect(page.getByRole('button',{name:'Thử lại',exact:true})).toBeVisible();
  await info.attach('P5C-list-retry',{body:await page.screenshot(),contentType:'image/png'});
  fail=false; await page.getByRole('button',{name:'Thử lại',exact:true}).click();
  await expect(page.getByRole('button',{name:'Thử lại',exact:true})).toHaveCount(0);
  await page.getByRole('button',{name:'Đăng xuất',exact:true}).click(); await login(page); await page.goto('/workspace/procedures');
  let failLookup=true; await page.route('**/order-contexts/search',route=>failLookup?route.abort('failed'):route.continue());
  await page.getByRole('button',{name:'Tạo chỉ định',exact:true}).click(); const dialog=page.getByRole('dialog');
  await expect(dialog.getByRole('button',{name:'Tải lại danh sách',exact:true})).toBeVisible();
  await info.attach('P5C-context-dropdown-retry',{body:await page.screenshot(),contentType:'image/png'});
  failLookup=false; await dialog.getByRole('button',{name:'Tải lại danh sách',exact:true}).click();
  await dialog.locator('input[type=search]').first().fill('Unknown synthetic encounter');
  await expect(dialog.getByText('Không có kết quả phù hợp. Thử tên hoặc mã khác, hoặc kiểm tra cấu hình tại cơ sở.',{exact:true})).toBeVisible();
  await info.attach('P5C-context-no-results',{body:await page.screenshot(),contentType:'image/png'});
});

test('P5C allocation collision, scheduled reschedule and cancellation require a fresh reason',async ({page},info)=>{
  test.setTimeout(90_000);
  await page.setViewportSize({width:1920,height:1080});
  const data=await procedureSetup('P5C scheduling'),first=await apiOrder(data);
  const doctor=await actor('doctor'); let second;
  try {
    const response=await call(doctor,'doctor','POST',`/encounters/${data.encounter.id}/orders`,{
      serviceId:data.service.id,reason:'Second synthetic request',priority:'ROUTINE',preparation:'',required:true,kind:'LAB'},`second-${first.id}`);
    expect(response.status()).toBe(200); second=await response.json();
  } finally {await doctor.dispose();}
  await apiAllocate(data,first,new Date(Date.now()+14400000).toISOString());
  await login(page); await openOrder(page,second);
  const dialog=page.getByRole('dialog');
  async function fillAllocation(hours:number) {
    await choose(dialog.getByRole('combobox',{name:/^Nhân sự thực hiện/}),'Synthetic tech');
    await dialog.locator('input[type=search]').nth(1).fill(data.room.name);
    await choose(dialog.getByRole('combobox',{name:/^Phòng thực hiện/}),data.room.name);
    await dialog.getByLabel('Thời điểm bắt đầu',{exact:false}).fill(localMinute(new Date(Date.now()+hours*3600000)));
    await dialog.getByLabel('Lý do phân lịch / đổi lịch',{exact:false}).fill('Synthetic scheduling decision');
  }
  await page.getByRole('button',{name:'Phân lịch / đổi lịch',exact:true}).click(); await fillAllocation(4);
  await dialog.getByRole('button',{name:'Phân lịch / đổi lịch',exact:true}).click();
  await expect(dialog).toContainText('Khung giờ vừa được đặt. Vui lòng tìm khung giờ khác.');
  await info.attach('P5C-real-allocation-collision409',{body:await page.screenshot(),contentType:'image/png'});
  page.once('dialog',prompt=>prompt.accept()); await dialog.getByRole('button',{name:'Hủy',exact:true}).click();
  await openOrder(page,first); await page.getByRole('button',{name:'Phân lịch / đổi lịch',exact:true}).click();
  await expect(dialog.getByRole('combobox',{name:/^Nhân sự thực hiện/})).toHaveValue(fixture.actors.tech);
  await fillAllocation(5); await submit(page,'Phân lịch / đổi lịch');
  await info.attach('P5C-scheduled-reschedule',{body:await page.screenshot({fullPage:true}),contentType:'image/png'});
  await openOrder(page,second); await page.getByRole('button',{name:'Phân lịch / đổi lịch',exact:true}).click();
  await fillAllocation(4); await submit(page,'Phân lịch / đổi lịch');
  await page.getByRole('button',{name:'Hủy chỉ định',exact:true}).click();
  await expect(dialog.getByLabel('Lý do hủy chỉ định',{exact:false})).toHaveValue('');
  await dialog.locator('.confirmation input').check(); await dialog.getByRole('button',{name:'Hủy chỉ định',exact:true}).click();
  await expect(dialog.locator('.field-error')).toContainText('Vui lòng nhập');
  await info.attach('P5C-cancel-reason-required',{body:await page.screenshot(),contentType:'image/png'});
  await dialog.getByLabel('Lý do hủy chỉ định',{exact:false}).fill('Synthetic no longer needed'); await submit(page,'Hủy chỉ định');
  await expect(page.locator('.detail-panel')).toContainText('Đã hủy');
  await expect(page.getByRole('button',{name:'Phân lịch / đổi lịch',exact:true})).toHaveCount(0);
  await info.attach('P5C-canceled-order',{body:await page.screenshot({fullPage:true}),contentType:'image/png'});
});

test('P5C stale eligible encounter and unauthorized clinical order show real failures',async ({page},info)=>{
  const data=await procedureSetup('P5C stale context'); await login(page); await page.goto('/workspace/procedures');
  await page.getByRole('button',{name:'Tạo chỉ định',exact:true}).click(); const dialog=page.getByRole('dialog');
  await dialog.locator('input[type=search]').first().fill(data.patient.fullName);
  await choose(dialog.getByRole('combobox',{name:/^Lượt khám/}),data.patient.fullName);
  await dialog.locator('input[type=search]').nth(1).fill(data.service.name);
  await choose(dialog.getByRole('combobox',{name:/^Dịch vụ/}),data.service.name);
  await dialog.getByLabel('Lý do chỉ định',{exact:false}).fill('Synthetic stale context');
  await completeEncounter(data.encounter.id);
  await dialog.getByRole('button',{name:'Tạo chỉ định',exact:true}).click();
  await expect(dialog).toContainText('Lượt khám đã kết thúc');
  await info.attach('P5C-real-closed-encounter409',{body:await page.screenshot(),contentType:'image/png'});
  page.once('dialog',prompt=>prompt.accept()); await dialog.getByRole('button',{name:'Hủy',exact:true}).click();
  const otherData=await procedureSetup('P5C clinical denial');
  await page.getByRole('button',{name:'Tạo chỉ định',exact:true}).click();
  await dialog.locator('input[type=search]').first().fill(otherData.patient.fullName);
  await choose(dialog.getByRole('combobox',{name:/^Lượt khám/}),otherData.patient.fullName);
  await dialog.locator('input[type=search]').nth(1).fill(otherData.service.name);
  await choose(dialog.getByRole('combobox',{name:/^Dịch vụ/}),otherData.service.name);
  await dialog.getByLabel('Lý do chỉ định',{exact:false}).fill('Synthetic disabled service');
  const admin=await actor('admin');
  const serviceBody={code:otherData.service.code,name:otherData.service.name,durationMinutes:20,bufferMinutes:5};
  try {
    expect((await call(admin,'admin','PUT',`/services/${otherData.service.id}`,{...serviceBody,version:0,enabled:false})).status()).toBe(200);
    const rejected=page.waitForResponse(r=>r.url().endsWith(`/encounters/${otherData.encounter.id}/orders`)&&r.request().method()==='POST');
    await dialog.getByRole('button',{name:'Tạo chỉ định',exact:true}).click(); expect((await rejected).status()).toBe(404);
    await expect(dialog.getByRole('textbox',{name:/^Lý do chỉ định/})).toHaveValue('Synthetic disabled service');
    await info.attach('P5C-real-disabled-service404',{body:await page.screenshot(),contentType:'image/png'});
    expect((await call(admin,'admin','PUT',`/services/${otherData.service.id}`,{...serviceBody,version:1,enabled:true})).status()).toBe(200);
  } finally {await admin.dispose();}
  page.once('dialog',prompt=>prompt.accept()); await dialog.getByRole('button',{name:'Hủy',exact:true}).click();
  const order=await apiOrder(otherData);
  await page.getByRole('button',{name:'Đăng xuất',exact:true}).click(); await login(page,'otherdoctor');
  await page.goto(`/workspace/procedures?id=${order.id}`);
  await expect(page.getByText(/Chỉ định hoặc lượt khám này không được phân công/)).toBeVisible();
  await page.getByText(/Chỉ định hoặc lượt khám này không được phân công/).scrollIntoViewIfNeeded();
  await expect(page.getByRole('button',{name:'Đăng xuất',exact:true})).toBeVisible();
  await info.attach('P5C-real-clinical-assignment403',{body:await page.screenshot(),contentType:'image/png'});
});
async function arrangedPharmacyPrescription(title:string,quantity=4) {
  const data = await arrange(title), doctor = await actor('doctor');
  try {
    const draft = await call(doctor,'doctor','POST',`/encounters/${data.encounter.id}/prescriptions`,{
      items:[{medicationId:data.medication.id,dose:'Synthetic',route:'Synthetic',frequency:'Synthetic',
        durationDays:2,quantity,instructions:'Synthetic instructions'}]});
    expect(draft.status()).toBe(200); const prescription = await draft.json();
    return {...data,prescription:await issueFixturePrescription(doctor,prescription)};
  } finally {await doctor.dispose();}
}
async function openPharmacyMedicine(page:Page,prescription:{id:string}) {
  await page.goto(`/workspace/pharmacy?id=${prescription.id}`);
  const medicines = page.locator('.view-section').filter({has:page.getByRole('heading',{name:'Các thuốc',exact:true})});
  await medicines.getByRole('button',{name:'Xem thông tin',exact:true}).click();
  return medicines;
}

test('P5B amendment keeps total ten minus two supplied while a new ten is independent',async ({page},info) => {
  await page.setViewportSize({width:1920,height:1080});
  const data = await arrangedPharmacyPrescription('P5B replacement quantity',10);
  const doctor = await actor('doctor'), pharmacist = await actor('pharm');
  let corrected, additional;
  try {
    expect((await call(pharmacist,'pharm','POST',`/prescriptions/${data.prescription.id}/medicine-events`,{
      itemId:data.prescription.items[0].id,kind:'DISPENSED',quantity:2,performedAt:new Date().toISOString(),
    },'p5b-quantity-first')).status()).toBe(200);
    const amendment = await call(doctor,'doctor','POST',`/prescriptions/${data.prescription.id}/amendments`,{
      version:data.prescription.version,reason:'Synthetic total replacement',
    });
    expect(amendment.status()).toBe(200);
    corrected = await issueFixturePrescription(doctor,await amendment.json());
    const created = await call(doctor,'doctor','POST',`/encounters/${data.encounter.id}/prescriptions`,{
      items:[{medicationId:data.medication.id,dose:'Synthetic',route:'Synthetic',frequency:'Synthetic',
        durationDays:2,quantity:10,instructions:'Synthetic additional prescription'}],
    });
    expect(created.status()).toBe(200);
    additional = await issueFixturePrescription(doctor,await created.json());
  } finally {await doctor.dispose(); await pharmacist.dispose();}
  expect(corrected.items[0].remainingDispense).toBe(8);
  expect(additional.items[0].remainingDispense).toBe(10);
  expect(corrected.items[0].remainingDispense+additional.items[0].remainingDispense).toBe(18);
  await login(page,'pharm');
  const medicines = await openPharmacyMedicine(page,corrected);
  const item = medicines.getByRole('row').filter({hasText:data.medication.name});
  const columns = (await medicines.getByRole('columnheader').allTextContents()).map(label => label.trim());
  const suppliedColumn = columns.indexOf('Đã cấp, gồm đơn trước'), remainingColumn = columns.indexOf('Còn có thể cấp');
  expect(suppliedColumn).toBeGreaterThanOrEqual(0); expect(remainingColumn).toBeGreaterThanOrEqual(0);
  await expect(item.getByRole('cell').nth(suppliedColumn)).toHaveText('2');
  await expect(item.getByRole('cell').nth(remainingColumn)).toHaveText('8');
  await expect(page.locator(`.record-details a[href="/workspace/pharmacy?id=${data.prescription.id}"]`)).toHaveText(data.prescription.code);
  await info.attach('P5B-amendment-total-ten-supplied-two-remaining-eight',{body:await page.screenshot({fullPage:true}),contentType:'image/png'});
  await medicines.getByRole('button',{name:'Ghi nhận cấp / dùng thuốc',exact:true}).click();
  await page.getByRole('dialog').getByLabel('Số lượng thực tế',{exact:false}).fill('8');
  const sent = page.waitForResponse(response => response.url().endsWith(`/prescriptions/${corrected.id}/medicine-events`)
    && response.request().method()==='POST');
  await submit(page,'Ghi nhận cấp / dùng thuốc'); expect((await sent).status()).toBe(200);
  const current = await (await page.request.get(prefix+`/prescriptions/${corrected.id}`,{
    headers:{'X-Medora-Actor':fixture.actors.pharm,'X-Medora-Facility':fixture.facilityId}})).json();
  expect(current.items[0].remainingDispense).toBe(0); expect(current.items[0].dispensedQuantity).toBe(10);
  await openPharmacyMedicine(page,additional);
  await info.attach('P5B-independent-new-prescription-ten',{body:await page.screenshot({fullPage:true}),contentType:'image/png'});
});

test('P5B pharmacy shows empty assignment, collapsed body filters and recoverable list failure',async ({page},info) => {
  await login(page,'otherpharm'); await page.goto('/workspace/pharmacy');
  await expect(page.getByText('Không có đơn thuốc phù hợp',{exact:true})).toBeVisible();
  await info.attach('P5B-empty-assignment',{body:await page.screenshot(),contentType:'image/png'});
  await expect(page.getByRole('button',{name:'Bộ lọc',exact:true})).toHaveAttribute('aria-expanded','false');
  await page.getByRole('button',{name:'Bộ lọc',exact:true}).click();
  await page.getByLabel('Tìm mã đơn, lượt khám hoặc bệnh nhân',{exact:false}).fill('Nobody synthetic P5B');
  await page.getByLabel('Trạng thái',{exact:true}).selectOption('');
  const searched = page.waitForResponse(response => response.url().endsWith('/pharmacy-queue/search'));
  await page.getByRole('button',{name:'Áp dụng bộ lọc',exact:true}).click();
  expect((await searched).status()).toBe(200);
  expect(page.url()).not.toContain('Nobody');
  await expect(page.getByText('Không có đơn thuốc phù hợp',{exact:true})).toBeVisible();
  await info.attach('P5B-no-results',{body:await page.screenshot(),contentType:'image/png'});
  let fail = true;
  await page.route('**/pharmacy-queue/search',route => fail ? route.abort('failed') : route.continue());
  await page.getByRole('button',{name:'Tải lại',exact:true}).click();
  await expect(page.getByRole('button',{name:'Thử lại',exact:true})).toBeVisible();
  await info.attach('P5B-list-transport-retry',{body:await page.screenshot(),contentType:'image/png'});
  fail = false;
  await page.getByRole('button',{name:'Thử lại',exact:true}).click();
  await expect(page.getByText('Không có đơn thuốc phù hợp',{exact:true})).toBeVisible();
});

test('P5B named item records dispense and administration, displays remaining quantities and history Retry',async ({page},info) => {
  const data = await arrangedPharmacyPrescription('P5B actual events');
  await login(page,'pharm');
  const medicines = await openPharmacyMedicine(page,data.prescription);
  const capturedTime = new Date(new Date(data.prescription.issuedAt).getTime()+1);
  await expect.poll(() => Date.now()>=capturedTime.getTime()).toBe(true);
  await page.clock.setFixedTime(capturedTime);
  const row = page.getByRole('row').filter({hasText:data.prescription.code}).first();
  await expect(row.getByRole('link',{name:data.prescription.code,exact:true})).toHaveAttribute('href',`/workspace/pharmacy?id=${data.prescription.id}`);
  await expect(row).not.toContainText(/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i);
  await info.attach('P5B-assigned-business-work',{body:await page.screenshot(),contentType:'image/png'});
  for (const kind of ['DISPENSED','ADMINISTERED']) {
    await expect(medicines.getByRole('heading',{name:'Các thuốc',exact:true})).toBeVisible();
    const expand = medicines.getByRole('button',{name:'Xem thông tin',exact:true});
    if (await expand.count()) await expand.click();
    await medicines.getByRole('button',{name:'Ghi nhận cấp / dùng thuốc',exact:true}).click();
    const dialog = page.getByRole('dialog');
    await expect(dialog.getByLabel('Số lượng thực tế',{exact:false})).toHaveValue('');
    await dialog.getByLabel('Loại sự kiện',{exact:false}).selectOption(kind);
    if (kind==='DISPENSED') {
      await dialog.getByLabel('Số lượng thực tế',{exact:false}).fill('1.2345');
      await dialog.locator('.confirmation input').check();
      await dialog.getByRole('button',{name:'Ghi nhận cấp / dùng thuốc',exact:true}).click();
      await expect(dialog.locator('.field-error')).toBeVisible();
      await expect(dialog.getByLabel('Số lượng thực tế',{exact:false})).toHaveAttribute('aria-invalid','true');
    }
    await dialog.getByLabel('Số lượng thực tế',{exact:false}).fill(kind==='DISPENSED' ? '1.5' : '1');
    const sent = page.waitForResponse(response => response.url().endsWith(`/prescriptions/${data.prescription.id}/medicine-events`)
      && response.request().method()==='POST');
    await submit(page,'Ghi nhận cấp / dùng thuốc');
    expect((await sent).status()).toBe(200);
    expect((await sent).request().postDataJSON().itemId).toBe(data.prescription.items[0].id);
    expect((await sent).request().postDataJSON().performedAt).toBe(capturedTime.toISOString());
    await info.attach(`P5B-${kind.toLowerCase()}-recorded`,{body:await page.screenshot(),contentType:'image/png'});
  }
  const detail = await (await page.request.get(prefix+`/prescriptions/${data.prescription.id}`,{
    headers:{'X-Medora-Actor':fixture.actors.pharm,'X-Medora-Facility':fixture.facilityId}})).json();
  expect(detail.items[0].remainingDispense).toBe(2.5); expect(detail.items[0].remainingAdministration).toBe(3);
  const history = page.locator('.view-section').filter({has:page.getByRole('heading',{name:'Lịch sử cấp / dùng thuốc',exact:true})});
  let fail = true;
  await page.route('**/medicine-events?*',route => fail ? route.abort('failed') : route.continue());
  await history.getByRole('button',{name:'Xem thông tin',exact:true}).click();
  await expect(history.getByRole('button',{name:'Thử lại',exact:true})).toBeVisible();
  fail = false; await history.getByRole('button',{name:'Thử lại',exact:true}).click();
  await expect(history).toContainText('Synthetic pharm');
  await expect(history).toContainText('Đã cấp phát'); await expect(history).toContainText('Đã dùng thuốc');
  await expect(history.getByRole('button',{name:'Trang sau',exact:true})).toBeDisabled();
  await info.attach('P5B-named-event-history',{body:await page.screenshot(),contentType:'image/png'});
});

test('P5B wrong pharmacist gets real scoped403 without denied patient detail or session loss',async ({page},info) => {
  const data = await arrangedPharmacyPrescription('P5B denied patient');
  await login(page,'otherpharm');
  const denied = page.waitForResponse(response => response.url().endsWith(`/prescriptions/${data.prescription.id}`));
  await page.goto(`/workspace/pharmacy?id=${data.prescription.id}`);
  expect((await denied).status()).toBe(403);
  await expect(page.locator('.detail-panel .notice')).toContainText('Đơn này không được phân công cho bạn.');
  await expect(page.getByRole('button',{name:'Đăng xuất',exact:true})).toBeVisible();
  await expect(page.locator('main')).not.toContainText(data.patient.fullName);
  await page.locator('.detail-panel .notice').scrollIntoViewIfNeeded();
  await info.attach('P5B-wrong-pharmacist-real403',{body:await page.screenshot(),contentType:'image/png'});
});

test('P5B stale quantity and canceled prescription give real409, retain input and refresh current state',async ({page},info) => {
  const data = await arrangedPharmacyPrescription('P5B changing supply');
  await login(page,'pharm'); const medicines = await openPharmacyMedicine(page,data.prescription);
  await medicines.getByRole('button',{name:'Ghi nhận cấp / dùng thuốc',exact:true}).click();
  const dialog = page.getByRole('dialog');
  await dialog.getByLabel('Số lượng thực tế',{exact:false}).fill('2');
  const pharmacy = await actor('pharm');
  try {
    expect((await call(pharmacy,'pharm','POST',`/prescriptions/${data.prescription.id}/medicine-events`,{
      itemId:data.prescription.items[0].id,kind:'DISPENSED',quantity:3,performedAt:new Date().toISOString()},'p5b-competing-event')).status()).toBe(200);
  } finally {await pharmacy.dispose();}
  await dialog.locator('.confirmation input').check();
  let refused = page.waitForResponse(response => response.url().endsWith('/medicine-events') && response.request().method()==='POST');
  await dialog.getByRole('button',{name:'Ghi nhận cấp / dùng thuốc',exact:true}).click();
  expect((await refused).status()).toBe(409);
  await expect(dialog.getByLabel('Số lượng thực tế',{exact:false})).toHaveValue('2');
  await dialog.getByRole('button',{name:'Tải bản mới, giữ nội dung đang nhập',exact:true}).click();
  await expect(dialog).toContainText('Còn có thể cấp');
  await expect(dialog.getByLabel('Số lượng thực tế',{exact:false})).toHaveValue('2');
  await info.attach('P5B-quantity-conflict-retained-input',{body:await page.screenshot(),contentType:'image/png'});
  const doctor = await actor('doctor');
  try {expect((await call(doctor,'doctor','POST',`/prescriptions/${data.prescription.id}/cancel`,{version:1,reason:'Stop supply in synthetic test'})).status()).toBe(200);}
  finally {await doctor.dispose();}
  await dialog.locator('.reconciliation input[type=checkbox]').check();
  refused = page.waitForResponse(response => response.url().endsWith('/medicine-events') && response.request().method()==='POST');
  await dialog.locator('.confirmation input').check();
  await dialog.getByRole('button',{name:'Ghi nhận cấp / dùng thuốc',exact:true}).click();
  expect((await refused).status()).toBe(409);
  await expect(dialog).toContainText('Đơn đã hủy');
  await info.attach('P5B-canceled-after-read-real409',{body:await page.screenshot(),contentType:'image/png'});
  await dialog.getByRole('button',{name:'Tải bản mới, giữ nội dung đang nhập',exact:true}).click();
  await dialog.locator('.reconciliation input[type=checkbox]').check();
  await expect(dialog.locator('.confirmation input')).toBeDisabled();
  await expect(dialog.getByRole('button',{name:'Ghi nhận cấp / dùng thuốc',exact:true})).toBeDisabled();
});

test('P5B reassigned pharmacist gets cumulative total and scoped predecessor denial without losing session',async ({page},info) => {
  const data = await arrangedPharmacyPrescription('P5B reassigned history',10);
  const doctor = await actor('doctor'), pharmacist = await actor('pharm');
  let corrected;
  try {
    expect((await call(pharmacist,'pharm','POST',`/prescriptions/${data.prescription.id}/medicine-events`,{
      itemId:data.prescription.items[0].id,kind:'DISPENSED',quantity:2,performedAt:new Date().toISOString(),
    },'p5b-reassigned-first')).status()).toBe(200);
    const draft = await call(doctor,'doctor','POST',`/prescriptions/${data.prescription.id}/amendments`,{
      version:data.prescription.version,reason:'Synthetic reassignment',
    });
    expect(draft.status()).toBe(200);
    corrected = await issueFixturePrescription(doctor,await draft.json(),fixture.actors.otherpharm);
  } finally {await doctor.dispose();await pharmacist.dispose();}
  expect(corrected.items[0].remainingDispense).toBe(8);
  await login(page,'otherpharm');
  await openPharmacyMedicine(page,corrected);
  const denied = page.waitForResponse(response => response.url().endsWith(`/prescriptions/${data.prescription.id}`));
  await page.locator(`.record-details a[href="/workspace/pharmacy?id=${data.prescription.id}"]`).click();
  expect((await denied).status()).toBe(403);
  await expect(page.locator('.detail-panel .notice')).toContainText('Đơn này không được phân công cho bạn.');
  await expect(page.getByRole('button',{name:'Đăng xuất',exact:true})).toBeVisible();
  await page.locator('.detail-panel .notice').scrollIntoViewIfNeeded();
  await info.attach('P5B-reassigned-predecessor-real403',{body:await page.screenshot(),contentType:'image/png'});
  await openPharmacyMedicine(page,corrected);
  await expect(page.getByRole('button',{name:'Ghi nhận cấp / dùng thuốc',exact:true})).toBeVisible();
});

test('P5A real named encounter workflow creates, edits, reviews, issues, exports, amends and cancels',async ({page},info) => {
  test.setTimeout(120_000);
  const data = await arrange('P5A lifecycle');
  await login(page);
  const prescription = await createDraft(page,data,true);
  const detail = page.locator('.detail-panel');
  await expect(detail).toContainText(data.patient.fullName);
  await expect(detail).toContainText(prescription.code);
  await info.attach('P5A-created-draft-business-list',{body:await page.screenshot(),contentType:'image/png'});
  await page.getByRole('button',{name:'Lưu nháp đơn thuốc',exact:true}).click();
  await page.getByRole('dialog').getByLabel('Liều dùng',{exact:false}).fill('Revised synthetic dose');
  await submit(page,'Lưu nháp đơn thuốc');
  await info.attach('P5A-saved-draft',{body:await page.screenshot(),contentType:'image/png'});
  await page.getByRole('button',{name:'Phát hành đơn thuốc',exact:true}).click();
  const dialog = page.getByRole('dialog');
  await choose(dialog.getByRole('combobox',{name:/^Dược sĩ/}),'Synthetic pharm');
  await dialog.getByRole('button',{name:'Xem kiểm tra an toàn',exact:true}).click();
  await dialog.getByLabel('Tôi đã đọc kết quả kiểm tra an toàn',{exact:true}).check();
  await info.attach('P5A-safety-review',{body:await page.screenshot(),contentType:'image/png'});
  const issued = page.waitForResponse(response => response.url().endsWith(`/prescriptions/${prescription.id}/issue`));
  await submit(page,'Phát hành đơn thuốc');
  expect((await issued).status()).toBe(200);
  await info.attach('P5A-issued-prescription',{body:await page.screenshot(),contentType:'image/png'});
  await expect(detail).toContainText('Synthetic pharm');
  await detail.getByRole('button',{name:/^Dược sĩ được phân công:/}).click();
  const staffDetail = page.getByRole('dialog');
  await expect(staffDetail).toContainText('qa.pharm');
  await expect(staffDetail).not.toContainText(data.patient.fullName);
  await info.attach('P5A-authorized-pharmacist-detail',{body:await page.screenshot(),contentType:'image/png'});
  await staffDetail.getByRole('button',{name:'Đóng',exact:true}).click();
  await page.getByRole('button',{name:'Tải dữ liệu đơn thuốc',exact:true}).click();
  const exported = page.waitForEvent('download');
  await submit(page,'Tải dữ liệu đơn thuốc');
  expect((await exported).suggestedFilename()).toBeTruthy();
  await page.getByRole('button',{name:'Điều chỉnh đơn thuốc',exact:true}).click();
  await page.getByRole('dialog').getByLabel('Lý do',{exact:false}).fill('Synthetic correction');
  await submit(page,'Điều chỉnh đơn thuốc');
  await expect(page.getByRole('button',{name:'Điều chỉnh đơn thuốc',exact:true})).toHaveCount(0);
  await expect(detail).toContainText('Nháp điều chỉnh');
  await info.attach('P5A-draft-amendment',{body:await page.screenshot(),contentType:'image/png'});
  await page.getByRole('button',{name:'Hủy đơn thuốc',exact:true}).click();
  await expect(page.getByRole('dialog')).toContainText('Nháp bổ sung cũng sẽ bị hủy');
  await page.getByRole('dialog').getByRole('textbox',{name:/^Lý do/}).fill('Stop parent and draft');
  await submit(page,'Hủy đơn thuốc');
  await expect(detail).toContainText('Đã hủy');
  await info.attach('P5A-canceled-chain',{body:await page.screenshot(),contentType:'image/png'});
});

test('P5A safety change gives real409 and recheck retains pharmacist and override reason',async ({page},info) => {
  const data = await arrange('P5A stale safety');
  await login(page); const prescription = await createDraft(page,data);
  await page.getByRole('button',{name:'Phát hành đơn thuốc',exact:true}).click();
  const dialog = page.getByRole('dialog');
  await choose(dialog.getByRole('combobox',{name:/^Dược sĩ/}),'Synthetic pharm');
  await dialog.getByRole('button',{name:'Xem kiểm tra an toàn',exact:true}).click();
  await dialog.getByLabel('Tôi đã đọc kết quả kiểm tra an toàn',{exact:true}).check();
  await dialog.getByLabel('Lý do ghi đè',{exact:false}).fill('Retained synthetic reason');
  const manager = await actor('manager');
  try {
    expect((await call(manager,'manager','PUT',`/medications/${data.medication.id}`,{
      code:data.medication.code,name:data.medication.name+' revised',ingredientCode:data.medication.ingredientCode,
      unit:data.medication.unit,enabled:true,version:data.medication.version})).status()).toBe(200);
  } finally {await manager.dispose();}
  await dialog.locator('.confirmation input').check();
  const refused = page.waitForResponse(response => response.url().endsWith(`/prescriptions/${prescription.id}/issue`));
  await dialog.getByRole('button',{name:'Phát hành đơn thuốc',exact:true}).click();
  expect((await refused).status()).toBe(409);
  await expect(dialog).toContainText('Hãy kiểm tra lại và xác nhận');
  await expect(dialog.getByLabel('Lý do ghi đè',{exact:false})).toHaveValue('Retained synthetic reason');
  await expect(dialog.getByRole('combobox',{name:/^Dược sĩ/})).toHaveValue(fixture.actors.pharm);
  await info.attach('P5A-real409-retained-input',{body:await page.screenshot(),contentType:'image/png'});
  await dialog.getByRole('button',{name:'Kiểm tra lại an toàn',exact:true}).click();
  await dialog.getByLabel('Tôi đã đọc kết quả kiểm tra an toàn',{exact:true}).check();
  await submit(page,'Phát hành đơn thuốc');
  await completeEncounter(data.encounter.id);
  await page.getByRole('button',{name:'Hủy đơn thuốc',exact:true}).click();
  await page.getByRole('dialog').getByRole('textbox',{name:/^Lý do/}).fill('Stop remaining supply after completed visit');
  await submit(page,'Hủy đơn thuốc');
  await expect(page.locator('.detail-panel')).toContainText('Đã hủy');
  await info.attach('P5A-cancel-issued-after-completion',{body:await page.screenshot(),contentType:'image/png'});
});

test('P5A restored unsent prescription requires an explicit new safety review',async ({page},info) => {
  const data = await arrange('P5A unsent review restore');
  await login(page); await createDraft(page,data);
  await page.getByRole('button',{name:'Phát hành đơn thuốc',exact:true}).click();
  const dialog = page.getByRole('dialog');
  await choose(dialog.getByRole('combobox',{name:/^Dược sĩ/}),'Synthetic pharm');
  await dialog.getByLabel('Lý do ghi đè',{exact:false}).fill('Preserved optional reason');
  await dialog.getByRole('button',{name:'Xem kiểm tra an toàn',exact:true}).click();
  await dialog.getByLabel('Tôi đã đọc kết quả kiểm tra an toàn',{exact:true}).check();
  await revokeDoctor();
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  await expect(page.getByRole('button',{name:'Đăng nhập',exact:true})).toBeVisible();
  await login(page,'doctor',false);
  await page.getByRole('button',{name:'Khôi phục bản nháp',exact:true}).click();
  await expect(dialog.getByLabel('Lý do ghi đè',{exact:false})).toHaveValue('Preserved optional reason');
  await expect(dialog.getByRole('combobox',{name:/^Dược sĩ/})).toHaveValue(fixture.actors.pharm);
  await dialog.locator('.confirmation input').check();
  await dialog.getByRole('button',{name:'Phát hành đơn thuốc',exact:true}).click();
  await expect(dialog.locator('.field-error')).toContainText('Hãy kiểm tra lại');
  await info.attach('P5A-restored-unsent-requires-review',{body:await page.screenshot(),contentType:'image/png'});
  await dialog.locator('.reconciliation input[type=checkbox]').check();
  await dialog.getByRole('button',{name:'Xem kiểm tra an toàn',exact:true}).click();
  await dialog.getByLabel('Tôi đã đọc kết quả kiểm tra an toàn',{exact:true}).check();
  await submit(page,'Phát hành đơn thuốc');
});

test('P5A lookup no-match and injected transport failure have explicit retry without exposing query in URL',async ({page},info) => {
  const data = await arrange('P5A lookup recovery');
  await login(page); await page.goto('/workspace/prescriptions');
  let fail = true;
  await page.route('**/prescription-contexts/search',route => fail ? route.abort('failed') : route.continue());
  await page.getByRole('button',{name:'Tạo nháp đơn thuốc',exact:true}).click();
  const dialog = page.getByRole('dialog');
  await expect(dialog.getByRole('button',{name:'Tải lại danh sách',exact:true})).toBeVisible();
  await info.attach('P5A-lookup-network-retry',{body:await page.screenshot(),contentType:'image/png'});
  fail = false;
  await dialog.getByRole('button',{name:'Tải lại danh sách',exact:true}).click();
  await dialog.locator('input[type=search]').fill('P5A definitely absent');
  await expect(dialog).toContainText('Không có kết quả phù hợp');
  await info.attach('P5A-lookup-empty',{body:await page.screenshot(),contentType:'image/png'});
  const found = page.waitForResponse(response => response.url().endsWith('/prescription-contexts/search')
    && response.request().postData()?.includes(data.patient.fullName)===true);
  await dialog.locator('input[type=search]').fill(data.patient.fullName);
  expect((await found).status()).toBe(200);
  await choose(dialog.getByRole('combobox',{name:/^Lượt khám/}),data.patient.fullName);
  expect(page.url()).not.toContain(data.patient.fullName);
  await dialog.getByLabel('Ngôn ngữ',{exact:false}).selectOption('en');
  const encounterChoice = dialog.getByRole('combobox',{name:/^Encounter/});
  await expect(encounterChoice).toHaveValue(data.encounter.id);
  await expect(encounterChoice.locator('option:checked')).toContainText('In consultation');
  await expect(encounterChoice.locator('option:checked')).not.toContainText('undefined');
  await info.attach('P5A-English-eligible-context',{body:await page.screenshot(),contentType:'image/png'});
});

test('P5A wrong assigned doctor gets real403 and no prescription detail',async ({page},info) => {
  const data = await arrange('P5A assignment');
  const doctor = await actor('doctor'); let prescription;
  try {
    const created = await call(doctor,'doctor','POST',`/encounters/${data.encounter.id}/prescriptions`,{items:[{
      medicationId:data.medication.id,dose:'Synthetic',route:'Synthetic',frequency:'Synthetic',durationDays:1,quantity:1,instructions:'Synthetic'}]});
    expect(created.status()).toBe(200); prescription = await created.json();
  } finally {await doctor.dispose();}
  await login(page,'otherdoctor');
  const denied = page.waitForResponse(response => response.url().endsWith(`/prescriptions/${prescription.id}`));
  await page.goto(`/workspace/prescriptions?id=${prescription.id}`);
  expect((await denied).status()).toBe(403);
  await expect(page.locator('.detail-panel')).toHaveCount(0);
  await info.attach('P5A-real403-assignment',{body:await page.screenshot(),contentType:'image/png'});
});

test('P5A catalog manager validates and saves medicines, rejects a duplicate rule, and versions the policy',async ({page},info) => {
  test.setTimeout(120_000);
  const data = await arrange('P5A catalog');
  await login(page,'manager'); await page.goto('/workspace/medications');
  await page.getByRole('button',{name:'Thêm thuốc',exact:true}).click();
  const dialog = page.getByRole('dialog');
  const code = `UI-${Date.now()}`, name = `Thuốc UI ${Date.now()}`;
  await dialog.getByLabel('Mã thuốc',{exact:false}).fill(code);
  await dialog.getByLabel('Tên thuốc',{exact:false}).fill(name);
  await dialog.getByLabel('Mã hoạt chất',{exact:false}).fill('P5ING');
  await dialog.getByRole('button',{name:'Thêm thuốc',exact:true}).click();
  await expect(dialog.locator('.field-error')).toContainText('Vui lòng nhập');
  await expect(dialog.getByLabel('Tên thuốc',{exact:false})).toHaveValue(name);
  await info.attach('P5A-invalid-unit-retained-name',{body:await page.screenshot(),contentType:'image/png'});
  await dialog.getByLabel('Đơn vị',{exact:false}).fill('tablet');
  await submit(page,'Thêm thuốc');
  await info.attach('P5A-medicine-created',{body:await page.screenshot(),contentType:'image/png'});
  await page.getByRole('row').filter({hasText:code}).getByRole('button').click();
  await page.getByRole('button',{name:'Cập nhật thuốc',exact:true}).click();
  await dialog.getByLabel('Mã hoạt chất',{exact:false}).fill('P5UPDATED');
  await submit(page,'Cập nhật thuốc');
  await expect(page.locator('.detail-panel')).toContainText('P5UPDATED');
  await info.attach('P5A-medicine-updated',{body:await page.screenshot(),contentType:'image/png'});
  await page.goto('/workspace/medication-rules');
  async function fillRule() {
    await choose(dialog.getByRole('combobox',{name:/^Thuốc chính/}),name);
    await choose(dialog.getByRole('combobox',{name:/^Thuốc tương tác/}),data.medication.name);
    await dialog.getByLabel('Thông điệp cảnh báo',{exact:false}).fill('Synthetic UI warning');
    await dialog.getByLabel('Nguồn quy tắc',{exact:false}).fill('Synthetic reviewed UI source');
  }
  await page.getByRole('button',{name:'Thêm quy tắc',exact:true}).click();
  await fillRule(); await submit(page,'Thêm quy tắc');
  await info.attach('P5A-rule-created',{body:await page.screenshot(),contentType:'image/png'});
  await page.getByRole('row').filter({hasText:'Synthetic UI warning'}).getByRole('button').click();
  await page.getByRole('button',{name:'Cập nhật quy tắc',exact:true}).click();
  await dialog.getByLabel('Thông điệp cảnh báo',{exact:false}).fill('Synthetic updated UI warning');
  await submit(page,'Cập nhật quy tắc');
  await expect(page.locator('.detail-panel')).toContainText('Synthetic updated UI warning');
  await info.attach('P5A-rule-updated',{body:await page.screenshot(),contentType:'image/png'});
  await page.getByRole('button',{name:'Thêm quy tắc',exact:true}).click();
  await fillRule();
  const refused = page.waitForResponse(response => response.url().endsWith('/medication-rules') && response.request().method()==='POST');
  await dialog.getByRole('button',{name:'Thêm quy tắc',exact:true}).click();
  expect((await refused).status()).toBe(409);
  await expect(dialog).toContainText('Đã có quy tắc đang bật');
  await expect(dialog.getByLabel('Nguồn quy tắc',{exact:false})).toHaveValue('Synthetic reviewed UI source');
  await info.attach('P5A-duplicate-rule-real409',{body:await page.screenshot(),contentType:'image/png'});
  page.once('dialog',confirmation => confirmation.accept());
  await dialog.getByRole('button',{name:'Hủy',exact:true}).click();
  await page.goto('/workspace/medication-policy');
  await page.getByRole('button',{name:'Ghi chính sách thuốc',exact:true}).click();
  await dialog.getByLabel('Phiên bản nguồn dữ liệu',{exact:false}).fill('');
  await dialog.locator('.confirmation input').check();
  await dialog.getByRole('button',{name:'Ghi chính sách thuốc',exact:true}).click();
  await expect(dialog.locator('.field-error')).toContainText('Vui lòng nhập');
  await dialog.getByLabel('Phiên bản nguồn dữ liệu',{exact:false}).fill('p5-ui-reviewed');
  await submit(page,'Ghi chính sách thuốc');
  await expect(page.locator('.resource-panel')).toContainText('p5-ui-reviewed');
  await info.attach('P5A-policy-version',{body:await page.screenshot(),contentType:'image/png'});
});

test('P5A completed encounter rejects an already selected create form with real409 and retained items',async ({page},info) => {
  const data = await arrange('P5A completed selection');
  await login(page); await page.goto('/workspace/prescriptions');
  await page.getByRole('button',{name:'Tạo nháp đơn thuốc',exact:true}).click();
  const dialog = page.getByRole('dialog');
  await dialog.locator('input[type=search]').first().fill(data.patient.fullName);
  await choose(dialog.getByRole('combobox',{name:/^Lượt khám/}),data.patient.fullName);
  await fillItem(dialog,data.medication);
  await completeEncounter(data.encounter.id);
  const refused = page.waitForResponse(response => response.url().endsWith(`/encounters/${data.encounter.id}/prescriptions`));
  await dialog.getByRole('button',{name:'Tạo nháp đơn thuốc',exact:true}).click();
  expect((await refused).status()).toBe(409);
  await expect(dialog).toContainText('Lượt khám đã kết thúc');
  await expect(dialog.getByLabel('Liều dùng',{exact:false})).toHaveValue('Synthetic dose');
  await info.attach('P5A-completed-encounter-real409',{body:await page.screenshot(),contentType:'image/png'});
});

test('P5A uncertain committed issue survives real session revocation and resends the exact original intent',async ({page},info) => {
  const data = await arrange('P5A uncertain issue');
  await login(page); const prescription = await createDraft(page,data);
  await page.getByRole('button',{name:'Phát hành đơn thuốc',exact:true}).click();
  const dialog = page.getByRole('dialog');
  await choose(dialog.getByRole('combobox',{name:/^Dược sĩ/}),'Synthetic pharm');
  await dialog.getByRole('button',{name:'Xem kiểm tra an toàn',exact:true}).click();
  await dialog.getByLabel('Tôi đã đọc kết quả kiểm tra an toàn',{exact:true}).check();
  await dialog.getByLabel('Lý do ghi đè',{exact:false}).fill('Retained exact synthetic reason');
  const attempts:{key:string|undefined;body:string|null}[] = [];
  let firstIssuedAt = '';
  await page.route(`**/prescriptions/${prescription.id}/issue`,async route => {
    attempts.push({key:route.request().headers()['idempotency-key'],body:route.request().postData()});
    const response = await route.fetch(); expect(response.status()).toBe(200);
    const saved = await response.json();
    if (attempts.length === 1) {firstIssuedAt = saved.issuedAt; await route.fulfill({response,body:'{truncated'});}
    else {expect(saved.issuedAt).toBe(firstIssuedAt); expect(saved.version).toBe(1); await route.fulfill({response});}
  });
  await dialog.locator('.confirmation input').check();
  await dialog.getByRole('button',{name:'Phát hành đơn thuốc',exact:true}).click();
  await expect(dialog).toContainText('Chưa xác định được kết quả');
  await revokeDoctor();
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  await expect(page.getByRole('button',{name:'Đăng nhập',exact:true})).toBeVisible();
  await login(page,'doctor',false);
  await page.getByRole('button',{name:'Khôi phục bản nháp',exact:true}).click();
  await expect(dialog).toContainText('Chưa xác định được kết quả');
  await expect(dialog.getByLabel('Lý do ghi đè',{exact:false})).toHaveValue('Retained exact synthetic reason');
  await expect(dialog.getByRole('button',{name:'Xem kiểm tra an toàn',exact:true})).toBeDisabled();
  await info.attach('P5A-uncertain-restored-exact-intent',{body:await page.screenshot(),contentType:'image/png'});
  await dialog.getByRole('button',{name:'Gửi lại đúng yêu cầu cũ (có thể ghi dữ liệu)',exact:true}).click();
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toBeVisible();
  expect(attempts).toHaveLength(2); expect(attempts[1]).toEqual(attempts[0]);
});
