import {test, expect, request, type APIRequestContext, type Page, type Locator} from '@playwright/test';
import {mkdirSync, readFileSync, writeFileSync} from 'node:fs';
import {resolve, dirname} from 'node:path';
import {createHash} from 'node:crypto';
import {displayDateInput, localDateTime} from '../src/lib/contracts';

// Reproduce the complete screenshot set against the isolated PostgreSQL fixture.
// Images are staged under target; publishing them is a separate, inspected step.
const fixture = JSON.parse(readFileSync(process.env.MEDORA_BROWSER_FIXTURE!, 'utf8'));
const prefix = `/api/facilities/${fixture.facilityId}`;
const output = resolve('../backend/target/uat-screenshots-new');
const clients = new Map<string, APIRequestContext>();
const captures: {file:string; route:string; requestedRoute:string; actor:string; purpose:string; sha256:string; bytes:number; httpStatus?:number; endpoint?:string}[] = [];
let requestedRoute = '/';

async function showRegion(region:Locator) {
  await region.evaluate(element => {element.scrollIntoView({block:'start'}); window.scrollBy(0, -88);});
}

test.use({viewport:{width:1920, height:1080}, deviceScaleFactor:2, locale:'vi-VN',
  timezoneId:'Asia/Ho_Chi_Minh', colorScheme:'light', reducedMotion:'reduce'});

async function actor(name:string) {
  let client = clients.get(name);
  if (!client) {
    client = await request.newContext({baseURL:fixture.apiOrigin});
    const csrf = await (await client.get('/api/auth/csrf')).json();
    expect((await client.post('/api/auth/login', {form:{username:`qa.${name}`, password:fixture.password},
      headers:{[csrf.headerName]:csrf.token}})).status()).toBe(204);
    clients.set(name, client);
  }
  return client;
}

async function api(name:string, method:string, path:string, data?:unknown, status=200) {
  const client = await actor(name);
  const csrf = await (await client.get('/api/auth/csrf')).json();
  const response = await client.fetch(path.startsWith('/api/') ? path : prefix + path, {
    method, data, headers:{[csrf.headerName]:csrf.token, 'X-Medora-Actor':fixture.actors[name],
      'X-Medora-Facility':fixture.facilityId, 'Idempotency-Key':crypto.randomUUID()},
  });
  expect(response.status(), `${method} ${path}: ${await response.text()}`).toBe(status);
  return status === 204 ? undefined : response.json();
}

async function createPatient(fullName:string, dateOfBirth:string, sex='FEMALE') {
  return api('reception', 'POST', '/patients', {fullName, dateOfBirth, sex}, 201);
}

async function visit(patientId:string, start=true) {
  let encounter = await api('reception', 'POST', '/check-ins', {patientId,
    doctorId:fixture.actors.doctor, nurseId:fixture.actors.nurse, identityVerified:true}, 201);
  if (start) encounter = await api('doctor', 'POST', `/encounters/${encounter.id}/start`, {version:encounter.version});
  return encounter;
}

async function clinicalRecord(encounterId:string) {
  const base = `/encounters/${encounterId}`;
  await api('nurse', 'POST', `${base}/vitals`, {temperatureC:36.7, pulseBpm:76, systolicMmhg:118,
    diastolicMmhg:76, respiratoryRate:18, spo2Percent:98, weightKg:56, heightCm:162,
    screening:'Dữ liệu sinh hiệu giả lập phục vụ UAT.', measuredAt:new Date(Date.now()-2000).toISOString(), verified:true}, 201);
  await api('doctor', 'POST', `${base}/history`, {kind:'HISTORY', content:'Hồ sơ giả lập UAT. Không sử dụng cho điều trị thực tế.'}, 201);
  await api('doctor', 'POST', `${base}/diagnoses`, {code:'DEMO-001', symptoms:'Tình huống khám minh họa; dữ liệu hoàn toàn giả lập.'}, 201);
  const note = await api('doctor', 'POST', `${base}/notes`, {
    subjective:'Người bệnh UAT đến khám theo lịch; đối chiếu đúng hồ sơ.',
    objective:'Sinh hiệu minh họa đã được điều dưỡng xác nhận.',
    assessment:'Đánh giá phục vụ kiểm thử luồng khám, không phải kết luận điều trị.',
    plan:'Hoàn tất các bước kiểm thử và hướng dẫn trong kịch bản UAT.'}, 201);
  await api('doctor', 'POST', `${base}/notes/${note.id}/sign`, {version:note.version});
}

async function seed() {
  const accountsPath = `/api/admin/facilities/${fixture.facilityId}/accounts`;
  const accounts = await api('admin', 'GET', accountsPath);
  const names:Record<string,string> = {reception:'Lễ tân UAT', doctor:'Bác sĩ Minh · UAT', nurse:'Điều dưỡng An · UAT',
    manager:'Quản lý cơ sở · UAT', pharm:'Dược sĩ Hà · UAT', tech:'Kỹ thuật viên Nam · UAT',
    cashier:'Thu ngân Mai · UAT', finance:'Tài chính · UAT', reviewer:'Kiểm soát tài chính · UAT',
    registrar:'Xác minh hồ sơ · UAT', auditor:'Kiểm toán · UAT'};
  for (const [key, displayName] of Object.entries(names)) {
    const account = accounts.items.find((row:{id:string}) => row.id === fixture.actors[key]);
    await api('admin', 'PUT', `${accountsPath}/${account.id}`, {displayName, status:account.status, version:account.version});
  }
  await api('admin', 'PUT', `/rooms/${fixture.roomId}`, {version:0, code:'P101', name:'Phòng khám tổng quát 101',
    roomType:'CONSULTATION', equipment:'', enabled:true});
  await api('admin', 'PUT', `/services/${fixture.serviceId}`, {version:0, code:'KHAM', name:'Khám tổng quát · UAT',
    durationMinutes:20, bufferMinutes:10, enabled:true});
  await api('manager', 'POST', '/service-prices', {serviceId:fixture.serviceId, amount:150000, currency:'VND',
    effectiveFrom:new Date(Date.now()-86400000).toISOString()});
  const policy = await api('manager', 'GET', '/clinic-policy');
  await api('manager', 'PUT', '/clinic-policy', {version:policy.version, autoRefundLimit:20000, dischargeApprovalRequired:false});
  await api('manager', 'PUT', '/medication-policy', {source:'Nguồn chính sách giả lập cho UAT Medora', dataVersion:'UAT-2026.12', enabled:true});
  const medicine = await api('manager', 'POST', '/medications', {code:'UAT-T01', name:'Thuốc minh họa UAT 01',
    ingredientCode:'UAT-ING-01', unit:'viên', enabled:true});
  await api('manager', 'POST', '/medications', {code:'UAT-T02', name:'Thuốc minh họa UAT 02',
    ingredientCode:'UAT-ING-02', unit:'viên', enabled:true});
  await api('manager', 'POST', '/medication-rules', {medicationId:medicine.id, kind:'CONTRAINDICATION',
    conditionCode:'UAT-ONLY', severity:'WARN', overridable:true, message:'Cảnh báo giả lập để kiểm thử; không áp dụng điều trị.',
    source:'Kịch bản an toàn thuốc UAT', enabled:true});
  const patient = await createPatient('UAT Nguyễn Minh Anh', '1998-05-12');
  const previous = await visit(patient.id);
  await api('doctor', 'PUT', `/encounters/${previous.id}/consultation-service`, {version:previous.version, serviceId:fixture.serviceId});
  await clinicalRecord(previous.id);
  const current = await api('doctor', 'GET', `/encounters/${previous.id}`);
  const waiting = await api('doctor', 'POST', `/encounters/${previous.id}/submit-for-closure`, {version:current.version});
  await api('doctor', 'POST', `/encounters/${previous.id}/complete`, {version:waiting.version,
    summary:'Hoàn tất lượt khám minh họa UAT.', instructions:'Hướng dẫn giả lập, không dùng điều trị.', followUp:'Theo kịch bản UAT.'});
  let invoice = await api('cashier', 'POST', `/encounters/${previous.id}/invoice`);
  invoice = await api('cashier', 'POST', `/invoices/${invoice.id}/issue`, {version:invoice.version});
  const payment = await api('cashier', 'POST', `/invoices/${invoice.id}/payments`, {
    amount:150000, currency:'VND', method:'CASH', receivedVerified:true});
  const refund = await api('finance', 'POST', '/refunds', {paymentId:payment.id, amount:10000, reason:'Hoàn nội bộ theo kịch bản UAT.'});
  const encounter = await visit(patient.id);
  await api('doctor', 'PUT', `/encounters/${encounter.id}/consultation-service`, {version:encounter.version, serviceId:fixture.serviceId});
  await clinicalRecord(encounter.id);
  await api('doctor', 'PUT', `/encounters/${encounter.id}/medication-profile`, {
    allergyStatus:'KNOWN_NONE', allergyCodes:[], conditionCodes:[], currentMedicationIds:[]});
  let rx = await api('doctor', 'POST', `/encounters/${encounter.id}/prescriptions`, {items:[{
    medicationId:medicine.id, dose:'Liều giả lập UAT', route:'Đường dùng minh họa', frequency:'Theo kịch bản UAT',
    durationDays:5, quantity:10, instructions:'Thuốc giả lập để kiểm thử cấp phát, không dùng điều trị.'}]});
  const safety = await api('doctor', 'GET', `/prescriptions/${rx.id}/safety`);
  rx = await api('doctor', 'POST', `/prescriptions/${rx.id}/issue`, {version:rx.version, pharmacistId:fixture.actors.pharm,
    safetyRevision:safety.safetyRevision, acknowledgedWarnings:safety.warnings.map((warning:{id:string}) => warning.id)});
  const rxDetail = await api('pharm', 'GET', `/prescriptions/${rx.id}`);
  await api('pharm', 'POST', `/prescriptions/${rx.id}/medicine-events`, {
    itemId:rxDetail.items[0].id, kind:'DISPENSED', quantity:2, performedAt:new Date().toISOString()});
  const labRoom = await api('admin', 'POST', '/rooms', {code:'XN201', name:'Phòng kỹ thuật 201 · UAT', roomType:'LAB', equipment:'', enabled:true}, 201);
  const labService = await api('admin', 'POST', '/services', {code:'UAT-XN', name:'Xét nghiệm minh họa UAT', durationMinutes:20, bufferMinutes:5, enabled:true}, 201);
  await api('admin', 'POST', '/provider-services', {providerId:fixture.actors.tech, serviceId:labService.id}, 204);
  let order = await api('doctor', 'POST', `/encounters/${encounter.id}/orders`, {serviceId:labService.id,
    reason:'Chỉ định giả lập trong kịch bản UAT.', priority:'ROUTINE', preparation:'Đối chiếu hồ sơ UAT trước khi thực hiện.', required:true, kind:'LAB'});
  order = await api('doctor', 'PUT', `/orders/${order.id}/allocation`, {version:order.version, staffId:fixture.actors.tech,
    roomId:labRoom.id, startsAt:new Date(Date.now()-1000).toISOString(), reason:'Phân công nguồn lực kiểm thử UAT.'});
  const client = await actor('doctor');
  const csrf = await (await client.get('/api/auth/csrf')).json();
  expect((await client.post(`${prefix}/encounters/${encounter.id}/attachments`, {
    headers:{[csrf.headerName]:csrf.token, 'X-Medora-Actor':fixture.actors.doctor, 'X-Medora-Facility':fixture.facilityId},
    multipart:{file:{name:'Ket-qua-minh-hoa-UAT.txt', mimeType:'text/plain', buffer:Buffer.from('Du lieu gia lap phuc vu UAT Medora.')}}})).status()).toBe(200);
  const second = await createPatient('UAT Trần Hoàng Nam', '1992-09-20', 'MALE');
  await visit(second.id, false);
  const third = await createPatient('UAT Lê Ngọc Mai', '2002-03-08');
  await visit(third.id, false);
  const fourth = await createPatient('UAT Phạm Gia Huy', '1987-11-25', 'MALE');
  const appointment = await api('reception', 'POST', '/appointments', {patientId:fourth.id,
    providerId:fixture.actors.doctor, serviceId:fixture.serviceId, roomId:fixture.roomId, startsAt:fixture.startsAt}, 201);
  const fifth = await createPatient('UAT Đỗ Khánh Linh', '1995-08-16');
  await api('reception', 'POST', '/appointments', {patientId:fifth.id, providerId:fixture.actors.doctor,
    serviceId:fixture.serviceId, roomId:fixture.roomId, startsAt:new Date(Date.parse(fixture.startsAt)+3600000).toISOString()}, 201);
  await api('reception', 'POST', '/merge-requests', {sourceId:fifth.id, targetId:fourth.id, reason:'Yêu cầu minh họa kiểm tra hồ sơ nghi trùng; chưa hợp nhất.'});
  await api('doctor', 'POST', `/encounters/${encounter.id}/discharge-requests`, {reason:'Yêu cầu minh họa theo kịch bản UAT.'});
  const template = await api('manager', 'POST', '/notification-templates', {code:'UAT_LICH_KHAM',
    body:'Thông báo UAT: lịch hẹn {{appointmentId}} bắt đầu lúc {{startsAt}}.', enabled:true});
  const notification = await api('reception', 'POST', '/notifications', {
    templateId:template.id, appointmentId:appointment.id, recipientId:fixture.actors.doctor});
  await expect.poll(async () => (await api('reception', 'GET', `/notifications/${notification.id}`)).status).toBe('DELIVERED');
  return {patient, encounter, previous, rx, order, invoice, payment, refund, appointment, notification, medicine, labRoom, labService};
}

async function login(page:Page, name:string) {
  await page.goto('/');
  const logout = page.getByRole('button', {name:'Đăng xuất', exact:true});
  const username = page.getByLabel('Tên đăng nhập', {exact:true});
  await expect(username.or(logout)).toBeVisible();
  if (await logout.isVisible()) {await logout.click(); await expect(username).toBeVisible();}
  await username.fill(`qa.${name}`);
  await page.getByLabel('Mật khẩu', {exact:true}).fill(fixture.password);
  await page.getByRole('button', {name:'Đăng nhập', exact:true}).click();
  await expect(logout).toBeVisible();
}

async function capture(page:Page, file:string, actorName:string, purpose:string, allowError=false) {
  await expect(page.locator('.loading')).toHaveCount(0);
  await expect(page.locator('[aria-busy=true]')).toHaveCount(0);
  // Next's screen-reader route announcer also has role=alert; it is not an error.
  if (!allowError) await expect(page.locator('.notice.error')).toHaveCount(0);
  await page.evaluate(async () => {await document.fonts.ready; await new Promise<void>(done => requestAnimationFrame(() => requestAnimationFrame(() => done())));});
  await page.mouse.move(1900, 1060);
  mkdirSync(dirname(resolve(output, file)), {recursive:true});
  const bytes = await page.screenshot({path:resolve(output, file), fullPage:false, animations:'disabled', caret:'hide', scale:'device'});
  captures.push({file, route:new URL(page.url()).pathname, requestedRoute:requestedRoute.split('?')[0], actor:actorName, purpose,
    bytes:bytes.length, sha256:createHash('sha256').update(bytes).digest('hex')});
}

function gallery() {
  const entities:Record<string,string> = {'&':'&amp;', '<':'&lt;', '>':'&gt;', '"':'&quot;', "'":'&#39;'};
  const escape = (text:string) => text.replace(/[&<>"']/g, character => entities[character]);
  const imagePath = (file:string) => '../../../doc/asset/screenshots/' + file.split('/').map(encodeURIComponent).join('/');
  const flow = captures.filter(item => item.file.includes('/FLOW-'));
  const overview = captures.filter(item => !item.file.includes('/FLOW-'));
  const roles:Record<string,string> = {reception:'Lễ tân', nurse:'Điều dưỡng', doctor:'Bác sĩ', pharm:'Dược sĩ',
    tech:'Kỹ thuật viên', cashier:'Thu ngân', finance:'Tài chính', reviewer:'Người duyệt độc lập', manager:'Quản lý', auditor:'Kiểm toán',
    admin:'Quản trị hệ thống', registrar:'Xác minh hồ sơ', anonymous:'Chưa đăng nhập'};
  const groups:Record<string,string> = {patients:'Hồ sơ', appointments:'Lịch hẹn & tiếp nhận', encounters:'Khám & hồ sơ',
    prescriptions:'Kê đơn', pharmacy:'Cấp thuốc', procedures:'Kỹ thuật', attachments:'Tệp riêng tư', billing:'Thu tiền & biên nhận',
    refunds:'Hoàn tiền', reports:'Báo cáo', audit:'Kiểm toán'};
  const firstGroup = new Set<string>();
  const links = flow.flatMap((item, index) => {
    const group = item.file.split('/')[0];
    if (firstGroup.has(group)) return [];
    firstGroup.add(group);
    return [`<a href="#flow-${index+1}">${escape(groups[group] ?? group)}</a>`];
  }).join('');
  const figure = (item:typeof captures[number], index:number, isFlow:boolean) => `<li id="${isFlow?'flow':'overview'}-${index+1}">
    <h2>${isFlow?String(index+1).padStart(2,'0')+' · ':''}${escape(item.purpose)}</h2>
    <p class="meta">${escape(roles[item.actor] ?? item.actor)}${item.httpStatus ? ' · HTTP '+item.httpStatus : ''} · ${escape(item.file)}</p>
    <a href="${imagePath(item.file)}" target="_blank" rel="noopener"><img src="${imagePath(item.file)}" width="3840" height="2160" loading="lazy" alt="${escape(item.purpose)}"></a></li>`;
  return `<!doctype html><html lang="vi"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    <title>MEDORA · Bộ ảnh UAT theo luồng</title><style>
    *{box-sizing:border-box}html{scroll-behavior:smooth}body{margin:0;background:#f4f8fc;color:#183c60;font:16px/1.6 'Segoe UI',Arial,sans-serif}
    main{max-width:1640px;margin:auto;padding:40px 28px}header{border-bottom:1px solid #c7d8e8;padding-bottom:24px}h1{font-size:32px;margin:0 0 12px}h2{font-size:20px;margin:0 0 6px}
    nav{display:flex;flex-wrap:wrap;gap:8px;margin:24px 0}nav a{padding:8px 14px;border:1px solid #bdcfe0;border-radius:6px;background:white;color:#174d84;text-decoration:none}
    ol{padding:0;list-style:none}li{background:white;border:1px solid #c7d8e8;border-radius:10px;padding:20px;margin:26px 0;scroll-margin-top:20px}
    .meta{color:#52677e;font-size:14px;overflow-wrap:anywhere;margin:0 0 16px}img{display:block;width:100%;height:auto;border:1px solid #dce6ef}
    details{margin-top:40px}summary{cursor:pointer;font-size:23px;font-weight:600}a:focus-visible,summary:focus-visible{outline:3px solid #2576bf;outline-offset:3px}
    @media(max-width:700px){main{padding:24px 12px}li{padding:12px}h1{font-size:26px}}@media print{nav{display:none}li{break-inside:avoid}}
    </style><main><header><h1>MEDORA · UAT theo luồng nghiệp vụ</h1>
    <p>Hồ sơ xuyên suốt: <strong>UAT Vũ Thanh Hà</strong>. Tiếp nhận → khám → kê/cấp thuốc → kỹ thuật → kết thúc → thu/hoàn tiền → báo cáo, kiểm toán.</p>
    <p>${flow.length} ảnh theo thứ tự thao tác và ${overview.length} ảnh tổng quan. PNG 3840×2160, tiếng Việt, cùng môi trường UAT với dữ liệu giả.</p>
    <p>Nhấp ảnh để mở bản 4K. Các bước xác nhận chỉ được chụp sau phản hồi thật từ máy chủ; ảnh lỗi ghi đúng trạng thái bị chặn.</p></header>
    <nav aria-label="Đi đến bước trong luồng UAT">${links}</nav><ol>${flow.map((item,index)=>figure(item,index,true)).join('')}</ol>
    <details><summary>${overview.length} ảnh tổng quan màn hình và vai trò</summary><ol>${overview.map((item,index)=>figure(item,index,false)).join('')}</ol></details></main></html>`;
}

async function captureFlow(page:Page, data:Awaited<ReturnType<typeof seed>>) {
  let currentActor = '';
  let step = 0;
  async function go(name:string, path:string) {
    if (name !== currentActor) {await login(page, name); currentActor = name;}
    requestedRoute = path;
    await page.goto(path);
    await expect(page.locator('#main')).toBeVisible();
    if (path.includes('?id=')) {
      await expect(page.locator('.detail-panel')).toBeVisible();
      await showRegion(page.locator('.detail-panel'));
    }
  }
  async function shot(group:string, name:string, purpose:string, allowError=false) {
    const filename = `${group}/FLOW-${String(++step).padStart(2, '0')}-${name}.png`;
    await capture(page, filename, currentActor, purpose, allowError);
  }
  async function save(label:string, endpoint:string, group:string, name:string, status=200, readOnly=false) {
    const dialog = page.getByRole('dialog');
    const confirmation = dialog.locator('.confirmation input');
    if (await confirmation.count()) await confirmation.check();
    await shot(group, `${name}-input`, `${label}: dữ liệu đã nhập, trước khi gửi.`);
    const sent = page.waitForResponse(response => response.url().endsWith(endpoint)
      && (readOnly || !['GET','HEAD'].includes(response.request().method())));
    await dialog.getByRole('button', {name:label, exact:true}).click();
    const response = await sent;
    expect(response.status(), await response.text()).toBe(status);
    await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.', {exact:true})).toBeVisible();
    const result = readOnly ? undefined : await response.json();
    await dialog.getByRole('button', {name:'Đóng', exact:true}).click();
    await expect(dialog).toHaveCount(0);
    if (await page.getByRole('tablist').count()) await showRegion(page.getByRole('tablist'));
    else if (await page.locator('.detail-panel').count()) await showRegion(page.locator('.detail-panel'));
    else await page.evaluate(() => window.scrollTo(0, 0));
    await shot(group, `${name}-confirmed`, `${label}: máy chủ xác nhận và giao diện sau cập nhật, HTTP ${status}.`);
    Object.assign(captures[captures.length-1], {httpStatus:status, endpoint});
    return result;
  }
  async function tab(name:string) {
    await page.getByRole('tab', {name, exact:true}).click();
    await showRegion(page.getByRole('tablist'));
  }
  const dialog = page.getByRole('dialog');
  // The overview case has finished using the shared technical slot.
  await api('doctor', 'POST', `/orders/${data.order.id}/actions`, {version:data.order.version,
    action:'CANCEL', reason:'Kết thúc kịch bản tổng quan; giải phóng nguồn lực cho kịch bản UAT đầu-cuối.'});
  await api('manager', 'POST', '/service-prices', {serviceId:data.labService.id, amount:50000,
    currency:'VND', effectiveFrom:new Date(Date.now()-86400000).toISOString()});
  await go('reception', '/workspace/patients');
  await page.getByRole('button', {name:'Tạo hồ sơ bệnh nhân', exact:true}).click();
  let patientPosts = 0;
  const countPatient = (req:import('@playwright/test').Request) => {
    if (req.method() === 'POST' && req.url().endsWith(`${prefix}/patients`)) patientPosts++;
  };
  page.on('request', countPatient);
  await dialog.getByRole('button', {name:'Tạo hồ sơ bệnh nhân', exact:true}).click();
  await expect(dialog.locator('.field-error').first()).toBeVisible();
  expect(patientPosts).toBe(0);
  await shot('patients', 'required-validation', 'Thiếu thông tin bắt buộc: hiện lỗi tại trường, chưa gửi POST.', true);
  await dialog.getByLabel(/^Họ và tên/).fill('UAT Vũ Thanh Hà');
  await dialog.getByLabel(/^Ngày sinh/).fill('18/06/1990');
  await dialog.getByRole('combobox', {name:/Giới tính/}).selectOption('FEMALE');
  const patient = await save('Tạo hồ sơ bệnh nhân', '/patients', 'patients', 'create-patient', 201);
  expect(patientPosts).toBe(1); page.off('request', countPatient);
  await expect(page.getByRole('table')).toContainText(patient.fullName);
  await go('reception', `/workspace/patients?id=${patient.id}`);
  await shot('patients', 'created-in-list', 'Mở hồ sơ vừa tạo, đối chiếu tên, mã bệnh nhân và ngày sinh trước khi đặt lịch.');
  await go('reception', '/workspace/appointments');
  await page.getByRole('button', {name:'Tạo lịch hẹn', exact:true}).click();
  await dialog.getByRole('searchbox', {name:/Bệnh nhân/}).fill(patient.fullName);
  await dialog.getByRole('combobox', {name:/Bệnh nhân/}).selectOption(patient.id);
  await dialog.getByRole('searchbox', {name:/Bác sĩ phụ trách/}).fill('Bác sĩ Minh');
  await dialog.getByRole('combobox', {name:/Bác sĩ phụ trách/}).selectOption(fixture.actors.doctor);
  await dialog.getByRole('combobox', {name:/Dịch vụ khám/}).selectOption(fixture.serviceId);
  await dialog.getByRole('combobox', {name:/^Phòng/}).selectOption(fixture.roomId);
  await dialog.getByLabel(/^Bắt đầu khám/).fill(displayDateInput(localDateTime(new Date(Date.parse(fixture.startsAt)+7200000).toISOString()), true));
  const appointment = await save('Tạo lịch hẹn', '/appointments', 'appointments', 'book', 201);
  await go('reception', `/workspace/appointments?id=${appointment.id}`);
  await page.getByRole('button', {name:'Xác nhận lịch', exact:true}).click();
  await save('Xác nhận lịch', `/appointments/${appointment.id}/transitions`, 'appointments', 'confirm');
  await page.getByRole('button', {name:'Xác minh và tiếp nhận', exact:true}).click();
  await dialog.getByRole('searchbox').fill('Điều dưỡng An');
  await dialog.getByRole('combobox', {name:/Điều dưỡng phụ trách/}).selectOption(fixture.actors.nurse);
  await dialog.getByRole('checkbox', {name:/Tôi đã đối chiếu và xác minh danh tính/}).check();
  const encounter = await save('Xác minh và tiếp nhận', '/check-ins', 'appointments', 'check-in', 201);
  await go('nurse', `/workspace/encounters?id=${encounter.id}`);
  await tab('Sinh hiệu'); await page.getByRole('button', {name:'Ghi sinh hiệu', exact:true}).click();
  await dialog.getByLabel(/^Mạch \(lần\/phút\)/).fill('78');
  await dialog.getByLabel(/^Thời điểm đo/).fill(displayDateInput(localDateTime(new Date(Date.now()-60000).toISOString()), true));
  await dialog.getByRole('checkbox', {name:'Đã xác minh thông tin đo'}).check();
  await save('Ghi sinh hiệu', `/encounters/${encounter.id}/vitals`, 'encounters', 'vitals', 201);
  await go('doctor', `/workspace/encounters?id=${encounter.id}`);
  await page.getByRole('button', {name:'Bắt đầu khám', exact:true}).click();
  await save('Bắt đầu khám', `/encounters/${encounter.id}/start`, 'encounters', 'start');
  await page.getByRole('button', {name:'Gửi kiểm tra kết thúc', exact:true}).click();
  await dialog.locator('.confirmation input').check();
  const rejected = page.waitForResponse(response => response.url().endsWith('/submit-for-closure'));
  await dialog.getByRole('button', {name:'Gửi kiểm tra kết thúc', exact:true}).click();
  expect((await rejected).status()).toBe(409);
  await expect(dialog.getByRole('alert')).toBeVisible();
  await shot('encounters', 'closure-blocked-409', 'Thiếu chẩn đoán và SOAP đã ký: máy chủ chặn kết thúc, không hiện thành công.', true);
  Object.assign(captures[captures.length-1], {httpStatus:409, endpoint:`/encounters/${encounter.id}/submit-for-closure`});
  page.once('dialog', prompt => prompt.accept());
  await dialog.getByRole('button', {name:'Hủy', exact:true}).click();
  await tab('Hồ sơ an toàn thuốc');
  await page.getByRole('button', {name:'Ghi hồ sơ an toàn thuốc', exact:true}).click();
  await dialog.getByRole('combobox', {name:/Tình trạng dị ứng/}).selectOption('KNOWN_NONE');
  await save('Ghi hồ sơ an toàn thuốc', `/encounters/${encounter.id}/medication-profile`, 'prescriptions', 'safety-profile');
  await tab('Chẩn đoán'); await page.getByRole('button', {name:'Ghi chẩn đoán', exact:true}).click();
  await dialog.getByRole('combobox', {name:/^Chẩn đoán trong danh mục/}).selectOption('DEMO-001');
  await dialog.getByLabel(/^Triệu chứng/).fill('Tình huống giả lập UAT, không sử dụng cho điều trị.');
  await save('Ghi chẩn đoán', `/encounters/${encounter.id}/diagnoses`, 'encounters', 'diagnosis', 201);
  await tab('Ghi chú SOAP'); await page.getByRole('button', {name:'Tạo ghi chú SOAP', exact:true}).click();
  for (const [section, value] of [['S','Người bệnh UAT đến khám theo lịch.'], ['O','Sinh hiệu minh họa đã được xác nhận.'],
    ['A','Đánh giá giả lập trong kịch bản UAT.'], ['P','Kiểm thử kê đơn, kỹ thuật và hoàn tất lượt khám.']]) {
    await dialog.getByLabel(new RegExp(`^${section} ·`)).fill(value);
  }
  const note = await save('Tạo ghi chú SOAP', `/encounters/${encounter.id}/notes`, 'encounters', 'soap-draft', 201);
  await page.getByRole('button', {name:'Ký ghi chú', exact:true}).click();
  await save('Ký ghi chú', `/encounters/${encounter.id}/notes/${note.id}/sign`, 'encounters', 'soap-sign');
  await tab('Đơn thuốc'); await page.getByRole('button', {name:'Tạo nháp đơn thuốc', exact:true}).click();
  await dialog.getByRole('button', {name:'Thêm dòng', exact:true}).click();
  const item = dialog.locator('.array-row');
  await item.getByRole('searchbox').fill(data.medicine.name);
  await item.getByRole('combobox').selectOption(data.medicine.id);
  for (const [label, value] of [['Liều dùng','Liều giả lập UAT'], ['Đường dùng','Minh họa'], ['Tần suất','Theo kịch bản UAT'],
    ['Số ngày','5'], ['Số lượng','10'], ['Hướng dẫn sử dụng','Thuốc giả lập để kiểm thử, không dùng điều trị.']]) {
    await item.getByLabel(label, {exact:false}).fill(value);
  }
  const prescription = await save('Tạo nháp đơn thuốc', `/encounters/${encounter.id}/prescriptions`, 'prescriptions', 'draft');
  await go('doctor', `/workspace/prescriptions?id=${prescription.id}`);
  await page.getByRole('button', {name:'Phát hành đơn thuốc', exact:true}).click();
  const pharmacistSearch = dialog.getByRole('searchbox');
  if (await pharmacistSearch.count()) await pharmacistSearch.fill('Dược sĩ Hà');
  await dialog.getByRole('combobox', {name:/^Dược sĩ/}).selectOption(fixture.actors.pharm);
  await dialog.getByRole('button', {name:'Xem kiểm tra an toàn', exact:true}).click();
  await dialog.getByLabel('Tôi đã đọc kết quả kiểm tra an toàn', {exact:true}).check();
  await save('Phát hành đơn thuốc', `/prescriptions/${prescription.id}/issue`, 'prescriptions', 'safety-and-issue');
  await go('pharm', `/workspace/pharmacy?id=${prescription.id}`);
  const medicines = page.locator('.view-section').filter({has:page.getByRole('heading', {name:'Các thuốc', exact:true})});
  await medicines.getByRole('button', {name:'Xem thông tin', exact:true}).click();
  await medicines.getByRole('button', {name:'Ghi nhận cấp / dùng thuốc', exact:true}).click();
  await dialog.getByLabel('Loại sự kiện', {exact:false}).selectOption('DISPENSED');
  await dialog.getByLabel('Số lượng thực tế', {exact:false}).fill('10');
  await save('Ghi nhận cấp / dùng thuốc', `/prescriptions/${prescription.id}/medicine-events`, 'pharmacy', 'dispense-ten');
  await go('doctor', `/workspace/encounters?id=${encounter.id}`);
  await tab('Chỉ định'); await page.getByRole('button', {name:'Tạo chỉ định', exact:true}).click();
  await dialog.getByRole('combobox', {name:/^Dịch vụ/}).selectOption(data.labService.id);
  await dialog.getByLabel('Lý do chỉ định', {exact:false}).fill('Chỉ định minh họa UAT.');
  await dialog.getByLabel('Hướng dẫn chuẩn bị', {exact:false}).fill('Đối chiếu đúng hồ sơ UAT trước khi thực hiện.');
  await dialog.getByRole('combobox', {name:/Loại chỉ định/}).selectOption('LAB');
  const order = await save('Tạo chỉ định', `/encounters/${encounter.id}/orders`, 'procedures', 'order');
  await go('doctor', `/workspace/procedures?id=${order.id}`);
  await page.getByRole('button', {name:'Phân lịch / đổi lịch', exact:true}).click();
  await dialog.getByRole('searchbox', {name:/Nhân sự thực hiện/}).fill('Kỹ thuật viên Nam');
  await dialog.getByRole('combobox', {name:/Nhân sự thực hiện/}).selectOption(fixture.actors.tech);
  await dialog.getByRole('searchbox', {name:/Phòng thực hiện/}).fill('Phòng kỹ thuật 201');
  await dialog.getByRole('combobox', {name:/Phòng thực hiện/}).selectOption(data.labRoom.id);
  await dialog.getByLabel('Thời điểm bắt đầu', {exact:false}).fill(displayDateInput(localDateTime(new Date().toISOString()), true));
  await dialog.getByLabel('Lý do phân lịch / đổi lịch', {exact:false}).fill('Phân công nguồn lực UAT cho đúng người bệnh.');
  await save('Phân lịch / đổi lịch', `/orders/${order.id}/allocation`, 'procedures', 'allocate');
  await go('tech', `/workspace/procedure-queue?id=${order.id}`);
  await page.getByRole('button', {name:'Bắt đầu thực hiện', exact:true}).click();
  await save('Bắt đầu thực hiện', `/orders/${order.id}/actions`, 'procedures', 'start');
  await page.getByRole('button', {name:'Tải tệp cho chỉ định', exact:true}).click();
  await dialog.locator('input[type=file]').setInputFiles({name:'Ket-qua-UAT-Vu-Thanh-Ha.txt', mimeType:'text/plain',
    buffer:Buffer.from('Ket qua gia lap phuc vu kich ban UAT, khong dung dieu tri.')});
  await save('Tải tệp cho chỉ định', `/encounters/${encounter.id}/attachments?orderId=${order.id}`, 'attachments', 'private-result');
  await page.getByRole('button', {name:'Ghi kết quả và hoàn tất', exact:true}).click();
  await dialog.getByLabel('Kết quả thực hiện', {exact:false}).fill('Kết quả minh họa UAT đã hoàn tất. Không dùng cho chẩn đoán thực tế.');
  await save('Ghi kết quả và hoàn tất', `/orders/${order.id}/actions`, 'procedures', 'complete');
  await go('doctor', `/workspace/procedures?id=${order.id}`);
  await page.getByRole('button', {name:'Xác nhận đã xem kết quả', exact:true}).click();
  await dialog.getByRole('textbox', {name:/^Lý do/}).fill('Đã đối chiếu kết quả giả lập UAT.');
  await save('Xác nhận đã xem kết quả', `/orders/${order.id}/review`, 'procedures', 'doctor-review');
  await go('doctor', `/workspace/encounters?id=${encounter.id}`);
  await page.getByRole('button', {name:'Gửi kiểm tra kết thúc', exact:true}).click();
  await save('Gửi kiểm tra kết thúc', `/encounters/${encounter.id}/submit-for-closure`, 'encounters', 'closure-ready');
  await page.getByRole('button', {name:'Kết thúc lượt khám', exact:true}).click();
  await dialog.getByLabel(/^Tóm tắt/).fill('Hoàn tất luồng UAT: khám, ký SOAP, cấp thuốc và xem kết quả kỹ thuật.');
  await dialog.getByLabel(/^Hướng dẫn sau khám/).fill('Dữ liệu giả lập, không dùng điều trị.');
  await dialog.getByLabel(/^Hướng dẫn tái khám/).fill('Theo kịch bản UAT.');
  await save('Kết thúc lượt khám', `/encounters/${encounter.id}/complete`, 'encounters', 'completed');
  await go('cashier', '/workspace/invoices');
  await page.getByRole('button', {name:'Lập hóa đơn từ lượt khám', exact:true}).click();
  await dialog.getByRole('searchbox').fill(patient.fullName);
  await dialog.getByRole('combobox', {name:/Lượt khám đã kết thúc/}).selectOption(encounter.id);
  const invoice = await save('Lập hóa đơn từ lượt khám', `/encounters/${encounter.id}/invoice`, 'billing', 'invoice');
  await go('cashier', `/workspace/invoices?id=${invoice.id}`);
  await page.getByRole('button', {name:'Phát hành hóa đơn', exact:true}).click();
  await save('Phát hành hóa đơn', `/invoices/${invoice.id}/issue`, 'billing', 'issue');
  await page.getByRole('button', {name:'Ghi nhận thanh toán', exact:true}).click();
  await dialog.getByRole('spinbutton', {name:/Số tiền đã nhận/}).fill('200000');
  await dialog.getByRole('combobox', {name:/Phương thức/}).selectOption('CASH');
  await dialog.getByRole('checkbox', {name:/Tôi đã xác minh cơ sở nhận đủ/}).check();
  const payment = await save('Ghi nhận thanh toán', `/invoices/${invoice.id}/payments`, 'billing', 'payment');
  expect(payment.invoice.status).toBe('PAID');
  await go('cashier', `/workspace/receipts?id=${payment.id}`);
  await page.getByRole('button', {name:'Tải biên nhận', exact:true}).click();
  const receiptDownload = page.waitForEvent('download');
  await save('Tải biên nhận', `/payments/${payment.id}/receipt`, 'billing', 'receipt-download', 200, true);
  const receipt = await receiptDownload;
  expect(receipt.suggestedFilename()).toBe(`${payment.code}.json`);
  await receipt.saveAs(resolve('../backend/target/uat-flow-receipt.json'));
  const receiptData = JSON.parse(readFileSync(resolve('../backend/target/uat-flow-receipt.json'), 'utf8'));
  expect(receiptData.id).toBe(payment.id);
  expect(receiptData.amount).toBe('200000');
  await go('finance', `/workspace/receipts?id=${payment.id}`);
  await page.getByRole('button', {name:'Yêu cầu hoàn tiền', exact:true}).click();
  await dialog.getByRole('spinbutton', {name:/Số tiền đề nghị hoàn/}).fill('10000');
  await dialog.getByRole('textbox', {name:/^Lý do/}).fill('Hoàn nội bộ minh họa UAT trong ngưỡng cộng dồn của khoản thu.');
  const refund = await save('Yêu cầu hoàn tiền', '/refunds', 'refunds', 'internal-refund');
  await go('finance', `/workspace/refunds?id=${refund.id}`);
  await shot('refunds', 'completed-state', 'Kết quả hoàn và lịch sử gắn đúng khoản thu gốc.');
  await go('finance', `/workspace/receipts?id=${payment.id}`);
  await page.getByRole('button', {name:'Yêu cầu hoàn tiền', exact:true}).click();
  await dialog.getByRole('spinbutton', {name:/Số tiền đề nghị hoàn/}).fill('30000');
  await dialog.getByRole('textbox', {name:/^Lý do/}).fill('Yêu cầu tiếp theo vượt ngưỡng cộng dồn: cần người khác duyệt trong kịch bản UAT.');
  const pending = await save('Yêu cầu hoàn tiền', '/refunds', 'refunds', 'independent-approval-required');
  expect(pending.status).toBe('PENDING_APPROVAL');
  await go('reviewer', `/workspace/refunds?id=${pending.id}`);
  await page.getByRole('button', {name:'Duyệt yêu cầu hoàn', exact:true}).click();
  await dialog.getByRole('combobox', {name:/Quyết định/}).selectOption('APPROVE');
  await dialog.getByRole('textbox', {name:/^Lý do/}).fill('Người duyệt độc lập đã đối chiếu khoản thu UAT.');
  await save('Duyệt yêu cầu hoàn', `/refunds/${pending.id}/approval`, 'refunds', 'independent-approval');
  await go('finance', `/workspace/refunds?id=${pending.id}`);
  await page.getByRole('button', {name:'Thực hiện hoàn tiền', exact:true}).click();
  await save('Thực hiện hoàn tiền', `/refunds/${pending.id}/execute`, 'refunds', 'execute-approved-refund');
  await go('manager', '/workspace/revenue');
  await shot('reports', 'cash-and-refund', 'Báo cáo thu chi cập nhật từ các giao dịch UAT vừa thực hiện.');
  await go('auditor', '/workspace/audit');
  await shot('audit', 'immutable-history', 'Nhật ký kiểm toán lưu các bước trong luồng UAT.');
}

test('complete coherent UAT screenshot set on real isolated application', async ({page}) => {
  test.setTimeout(600000);
  mkdirSync(output, {recursive:true});
  try {
    const data = await seed();
    const flowOnly = process.env.MEDORA_UAT_FLOW_ONLY === 'true';
    if (!flowOnly) {
    await page.goto('/');
    await expect(page.getByRole('button', {name:'Đăng nhập', exact:true})).toBeVisible();
    await capture(page, 'Login.png', 'anonymous', 'Đăng nhập, không hiển thị mật khẩu.');
    let currentActor = '';
    async function screen(name:string, route:string, file:string, purpose:string) {
      if (currentActor !== name) {await login(page, name); currentActor = name;}
      requestedRoute = route;
      await page.goto(route);
      await expect(page.locator('#main')).toBeVisible();
      if (route.includes('?id=')) {
        await expect(page.locator('.detail-panel')).toBeVisible();
        await page.locator('.detail-panel').evaluate(element => element.scrollIntoView({block:'start'}));
      }
      if (route.startsWith('/workspace/longitudinal') || route.startsWith('/workspace/medication-profile')) {
        const tab = route.startsWith('/workspace/longitudinal') ? 'Lượt khám trước' : 'Hồ sơ an toàn thuốc';
        await page.getByRole('tab', {name:tab, exact:true}).click();
        await page.getByRole('tablist').evaluate(element => element.scrollIntoView({block:'start'}));
        if (tab === 'Lượt khám trước') await expect(page.getByRole('tabpanel')).toContainText(data.previous.code);
      }
      if (route === '/workspace/provider-services') {
        await page.getByRole('button', {name:'Bổ sung năng lực', exact:true}).click();
        const dialog = page.getByRole('dialog');
        await dialog.getByRole('searchbox').fill('Bác sĩ Minh');
        await dialog.getByRole('combobox', {name:/Bác sĩ hoặc kỹ thuật viên/}).selectOption(fixture.actors.doctor);
        await dialog.getByRole('combobox', {name:/Dịch vụ khám/}).selectOption(fixture.serviceId);
      }
      await capture(page, file, name, purpose);
      if (route === '/workspace/provider-services') {
        page.once('dialog', dialog => dialog.accept());
        await page.getByRole('dialog').getByRole('button', {name:'Hủy', exact:true}).click();
      }
    }
    await screen('reception', '/', 'UAT-01-Reception-Home.png', 'Tổng quan tiếp nhận có lượt đang hoạt động.');
    await screen('reception', '/workspace/appointments', 'UAT-02-Appointments.png', 'Lịch hẹn cùng ngày có dữ liệu UAT.');
    await screen('reception', '/workspace/queue', 'UAT-03-Reception-Queue.png', 'Hàng đợi tiếp nhận, các trạng thái khác nhau.');
    await screen('reception', '/workspace/patients', 'UAT-15-Patients.png', 'Danh sách hồ sơ hành chính UAT.');
    await screen('nurse', `/workspace/encounters?id=${data.encounter.id}`, 'UAT-04-Nurse-Encounters.png', 'Điều dưỡng xem đúng lượt được phân công.');
    await page.getByRole('tab', {name:'Sinh hiệu', exact:true}).click();
    await page.getByRole('tablist').evaluate(element => element.scrollIntoView({block:'start'}));
    await capture(page, 'UAT-37-Vitals.png', 'nurse', 'Sinh hiệu đã xác nhận từ API thật.');
    await screen('doctor', `/workspace/encounters?id=${data.encounter.id}`, 'UAT-05-Doctor-Encounters.png', 'Bác sĩ và ngữ cảnh lượt khám.');
    await page.getByRole('tab', {name:'Ghi chú SOAP', exact:true}).click();
    await page.getByRole('tablist').evaluate(element => element.scrollIntoView({block:'start'}));
    await capture(page, 'UAT-38-Signed-SOAP.png', 'doctor', 'Ghi chú SOAP đã ký.');
    await screen('doctor', '/workspace/encounters', 'PatientList-doctor.png', 'Danh sách lượt khám thuộc bác sĩ.');
    await screen('doctor', `/workspace/longitudinal?id=${data.encounter.id}`, 'UAT-16-Prior-Encounters.png', 'Đường dẫn hồ sơ trước qua ngữ cảnh được phân công.');
    await screen('doctor', `/workspace/medication-profile?id=${data.encounter.id}`, 'UAT-17-Medication-Profile.png', 'Hồ sơ an toàn thuốc đã cập nhật.');
    await screen('doctor', '/workspace/prescriptions', 'UAT-06-Prescriptions.png', 'Đơn đã phát hành có tên người bệnh.');
    await screen('doctor', '/workspace/procedures', 'UAT-07-Service-Orders.png', 'Chỉ định đã được phân công kỹ thuật.');
    await screen('doctor', '/workspace/attachments', 'UAT-18-Private-Attachments.png', 'Tệp riêng tư trong phạm vi lượt khám.');
    await screen('doctor', `/workspace/inbox?id=${data.notification.id}`, 'UAT-19-Inbox.png', 'Thông báo nội bộ đã chuyển đúng người nhận.');
    await screen('pharm', `/workspace/pharmacy?id=${data.rx.id}`, 'UAT-08-Pharmacy-Queue.png', 'Nhà thuốc được phân công, đã cấp một phần.');
    await screen('tech', `/workspace/procedure-queue?id=${data.order.id}`, 'UAT-09-Technician-Queue.png', 'Kỹ thuật viên xem đúng chỉ định được phân công.');
    await screen('cashier', '/workspace/invoices', 'UAT-10-Invoices.png', 'Hóa đơn đã thanh toán của lượt hoàn tất.');
    await screen('cashier', '/workspace/receipts', 'UAT-11-Receipts.png', 'Khoản thu và số còn có thể hoàn.');
    await screen('finance', `/workspace/refunds?id=${data.refund.id}`, 'UAT-20-Refunds.png', 'Hoàn nội bộ theo chính sách, có lịch sử.');
    for (const [route, file, purpose] of [
      ['operations', 'UAT-12-Operations-Report.png', 'Báo cáo vận hành có dữ liệu từ luồng UAT.'],
      ['revenue', 'UAT-13-Revenue-Report.png', 'Báo cáo thu chi có khoản thu và hoàn nội bộ.'],
      ['medications', 'UAT-21-Medications.png', 'Danh mục thuốc giả lập.'],
      ['medication-rules', 'UAT-22-Medication-Rules.png', 'Quy tắc an toàn giả lập.'],
      ['medication-policy', 'UAT-23-Medication-Policy.png', 'Nguồn chính sách thuốc được bật.'],
      ['prices', 'UAT-24-Service-Prices.png', 'Bảng giá dịch vụ và hiệu lực.'],
      ['clinic-policy', 'UAT-25-Clinic-Policy.png', 'Chính sách hoàn nội bộ và duyệt ra về.'],
      ['discharge-approvals', 'UAT-26-Discharge-Approvals.png', 'Yêu cầu duyệt ra về chờ quyết định.'],
      ['notification-templates', 'UAT-27-Notification-Templates.png', 'Mẫu thông báo nội bộ.'],
      ['diagnosis-admin', 'UAT-28-Diagnosis-Catalog.png', 'Danh mục chẩn đoán minh họa.'],
    ]) await screen('manager', `/workspace/${route}`, file, purpose);
    await screen('reception', '/workspace/notifications', 'UAT-29-Sent-Notifications.png', 'Trạng thái thông báo đã gửi.');
    await screen('registrar', '/workspace/merges', 'UAT-30-Merge-Requests.png', 'Hồ sơ yêu cầu xác minh hợp nhất.');
    for (const [route, file, purpose] of [
      ['rooms', 'UAT-31-Rooms.png', 'Phòng khám và phòng kỹ thuật.'],
      ['services', 'UAT-32-Services.png', 'Dịch vụ và thời lượng xếp lịch.'],
      ['staff-schedules', 'UAT-33-Staff-Schedules.png', 'Ca làm phục vụ nguồn lực trong ngày.'],
      ['provider-services', 'UAT-34-Provider-Services.png', 'Biểu mẫu quản lý năng lực dịch vụ.'],
      ['accounts', 'UAT-35-Staff-Accounts.png', 'Nhân sự UAT theo vai trò độc lập.'],
      ['roles', 'UAT-36-Roles.png', 'Danh mục vai trò và phân quyền.'],
    ]) await screen('admin', `/workspace/${route}`, file, purpose);
    await screen('auditor', '/workspace/audit', 'UAT-14-Audit-Log.png', 'Audit ghi nhận các thao tác UAT thật, không narrative lâm sàng.');
    await login(page, 'auditor'); currentActor = 'auditor';
    await page.goto('/workspace/patient-audit');
    requestedRoute = '/workspace/patient-audit';
    await page.getByRole('searchbox').fill(data.patient.fullName);
    await page.getByRole('combobox', {name:/Bệnh nhân/}).selectOption(data.patient.id);
    await page.getByRole('button', {name:'Áp dụng bộ lọc', exact:true}).click();
    await expect(page.locator('table')).toBeVisible();
    await capture(page, 'UAT-39-Patient-Audit.png', 'auditor', 'Lịch sử kiểm toán hồ sơ được chọn bằng tên.');
    await login(page, 'doctor'); currentActor = 'doctor';
    await page.goto('/workspace/availability');
    requestedRoute = '/workspace/availability';
    await page.getByRole('searchbox').fill('Bác sĩ Minh');
    await page.getByRole('combobox', {name:/Bác sĩ phụ trách/}).selectOption(fixture.actors.doctor);
    await page.getByRole('combobox', {name:/Dịch vụ khám/}).selectOption(fixture.serviceId);
    await page.getByRole('combobox', {name:/^Phòng/}).selectOption(fixture.roomId);
    await page.getByRole('button', {name:'Áp dụng bộ lọc', exact:true}).click();
    await expect(page.locator('table')).toBeVisible();
    await capture(page, 'Khung giờ trống - doctor.png', 'doctor', 'Khung trống đã tra qua tên bác sĩ/dịch vụ/phòng.');
    expect(captures).toHaveLength(42);
    }
    await captureFlow(page, data);
    writeFileSync(resolve(output, 'manifest.json'), JSON.stringify({synthetic:true, sourceCommit:process.env.MEDORA_UAT_COMMIT,
      viewport:{width:1920, height:1080}, deviceScaleFactor:2, pixels:{width:3840, height:2160}, locale:'vi-VN',
      timezone:'Asia/Ho_Chi_Minh', overviewIncluded:!flowOnly,
      app:'Real Next frontend with isolated PostgreSQL/API fixture; dev indicator disabled by documented configuration', captures}, null, 2)+'\n');
    writeFileSync(resolve(output, 'index.html'), gallery());
    expect(captures).toHaveLength(flowOnly ? 64 : 106);
  } finally {
    await Promise.all([...clients.values()].map(client => client.dispose()));
  }
});
