import {test, expect, request, type APIRequestContext, type Page} from '@playwright/test';
import {readFileSync} from 'node:fs';
import {displayDateInput, localDateTime} from '../src/lib/contracts';

const fixture = JSON.parse(readFileSync(process.env.MEDORA_BROWSER_FIXTURE!, 'utf8'));
const prefix = `/api/facilities/${fixture.facilityId}`;
const patients: {id:string; fullName:string; code:string}[] = [];
test.describe.configure({mode:'serial'});

async function actor(name:string) {
  const api = await request.newContext({baseURL:fixture.apiOrigin});
  const csrf = await (await api.get('/api/auth/csrf')).json();
  expect((await api.post('/api/auth/login', {form:{username:`qa.${name}`, password:fixture.password},
    headers:{[csrf.headerName]:csrf.token}})).status()).toBe(204);
  return api;
}

async function mutate(api:APIRequestContext, name:string, path:string, data:unknown) {
  const csrf = await (await api.get('/api/auth/csrf')).json();
  return api.post(prefix + path, {data, headers:{[csrf.headerName]:csrf.token,
    'X-Medora-Actor':fixture.actors[name], 'X-Medora-Facility':fixture.facilityId}});
}

async function login(page:Page, name='reception') {
  await page.goto('/');
  await page.getByLabel('Tên đăng nhập', {exact:true}).fill(`qa.${name}`);
  await page.getByLabel('Mật khẩu', {exact:true}).fill(fixture.password);
  await page.getByRole('button', {name:'Đăng nhập', exact:true}).click();
  await expect(page.getByRole('button', {name:'Đăng xuất'})).toBeVisible();
}

test.beforeAll(async () => {
  const api = await actor('reception');
  try {
    for (let index=0; index<7; index++) {
      const response = await mutate(api, 'reception', '/patients', {
        fullName:`P3 synthetic active ${index}`, dateOfBirth:'2000-01-02', sex:'UNKNOWN',
      });
      expect(response.status()).toBe(201);
      const patient = await response.json();
      patients.push(patient);
      expect((await mutate(api, 'reception', '/check-ins', {patientId:patient.id,
        doctorId:fixture.actors.doctor, identityVerified:true})).status()).toBe(201);
    }
  } finally { await api.dispose(); }
});

test('Today shows five of seven with authorized patient links and a distinct full queue', async ({page}, info) => {
  await login(page);
  await expect(page.getByText('Hiển thị 5 trong 7 lượt đang hoạt động', {exact:true})).toBeVisible();
  const table = page.getByRole('table', {name:'Tóm tắt lượt khám đang hoạt động'});
  await expect(table.getByRole('row')).toHaveCount(6);
  const link = table.getByRole('link', {name:new RegExp(patients[0].fullName)});
  await expect(link).toHaveAttribute('href', `/workspace/patients?id=${patients[0].id}`);
  await page.screenshot({path:info.outputPath('p3-today-five-and-total.png'), fullPage:true});
  await link.click();
  await expect(page.locator('.detail-panel')).toContainText(patients[0].code);
  expect(page.url()).not.toContain(patients[0].fullName);
  const stored = await page.evaluate(() => JSON.stringify({...localStorage, ...sessionStorage}));
  expect(stored).not.toContain(patients[0].fullName);
  await page.goto('/');
  await page.getByRole('link', {name:'Xem tất cả', exact:true}).click();
  await expect(page).toHaveURL(/\/workspace\/queue$/);
  await expect(page.getByRole('table', {name:'Lượt khám đang hoạt động'}).getByRole('row')).toHaveCount(8);
  await page.getByRole('button', {name:'Bộ lọc', exact:true}).click();
  await page.getByRole('combobox', {name:'Trạng thái lượt khám'}).selectOption('AWAITING_CLOSURE');
  await page.getByRole('button', {name:'Áp dụng bộ lọc', exact:true}).click();
  await expect(page.getByText('Không có lượt khám đang hoạt động', {exact:true})).toBeVisible();
  await page.screenshot({path:info.outputPath('p3-active-queue-empty.png'), fullPage:true});
  await page.getByRole('button', {name:'Bộ lọc', exact:true}).click();
  await page.getByRole('button', {name:'Đặt lại', exact:true}).click();
  await expect(page.getByRole('table', {name:'Lượt khám đang hoạt động'}).getByRole('row')).toHaveCount(8);
  await expect(page.getByRole('button', {name:'Trang sau', exact:true})).toBeDisabled();
  await page.screenshot({path:info.outputPath('p3-full-active-queue.png'), fullPage:true});
});

test('queue nurse assignment uses real references and assigned-only nurse scope', async ({page}, info) => {
  await login(page);
  await page.goto('/workspace/queue');
  await page.getByRole('table', {name:'Lượt khám đang hoạt động'}).getByRole('row')
    .filter({hasText:patients[0].fullName}).getByRole('button').click();
  await page.getByRole('button', {name:'Phân công điều dưỡng', exact:true}).click();
  const dialog = page.getByRole('dialog');
  await dialog.getByRole('combobox', {name:/^Điều dưỡng/}).selectOption(fixture.actors.nurse);
  const saved = page.waitForResponse(r => r.request().method()==='PUT' && r.url().endsWith('/nurse'));
  await dialog.getByRole('button', {name:'Phân công điều dưỡng', exact:true}).click();
  expect((await saved).status()).toBe(200);
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.', {exact:true})).toBeVisible();
  await page.screenshot({path:info.outputPath('p3-nurse-assignment.png'), fullPage:true});
  await dialog.getByRole('button', {name:'Đóng', exact:true}).click();
  await page.getByRole('button', {name:'Đăng xuất'}).click();
  await login(page, 'nurse');
  await expect(page.getByText('Hiển thị 1 trong 1 lượt đang hoạt động', {exact:true})).toBeVisible();
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(2);
});

test('pending overlong date filter does not fetch or replace applied data and Reset recovers', async ({page}, info) => {
  await login(page);
  await page.goto('/workspace/appointments');
  const filters = page.getByRole('button', {name:'Bộ lọc', exact:true});
  await expect(filters).toHaveAttribute('aria-expanded', 'false');
  await page.screenshot({path:info.outputPath('p3-appointment-filter-closed.png'), fullPage:true});
  await filters.click();
  await page.screenshot({path:info.outputPath('p3-appointment-filter-open.png'), fullPage:true});
  const from = page.getByLabel('Từ thời điểm', {exact:false});
  const to = page.getByLabel('Đến trước thời điểm', {exact:false});
  await from.fill(displayDateInput(localDateTime(fixture.startsAt), true));
  await to.fill(displayDateInput(localDateTime(new Date(Date.parse(fixture.startsAt)+32*86400000).toISOString()), true));
  let reads = 0;
  page.on('request', r => {if (r.method()==='GET' && /\/appointments\?/.test(r.url())) reads++;});
  await page.getByRole('button', {name:'Áp dụng bộ lọc', exact:true}).click();
  await expect(page.locator('.filters [role="alert"]')).toBeVisible();
  await expect(from).toHaveValue(displayDateInput(localDateTime(fixture.startsAt), true));
  expect(reads).toBe(0);
  await page.screenshot({path:info.outputPath('p3-date-range-retained.png'), fullPage:true});
  await page.getByRole('button', {name:'Đặt lại', exact:true}).click();
  await expect(page.locator('.filters [role="alert"]')).toHaveCount(0);
  await expect.poll(() => reads).toBe(1);
  await expect(filters).toHaveAttribute('aria-expanded', 'false');
  await filters.click();
  await from.fill(displayDateInput(localDateTime(fixture.startsAt), true));
  await to.fill(displayDateInput(localDateTime(new Date(Date.parse(fixture.startsAt)+3600000).toISOString()), true));
  const applied=page.waitForResponse(r => r.request().method()==='GET' && /\/appointments\?/.test(r.url()));
  await page.getByRole('button', {name:'Áp dụng bộ lọc', exact:true}).click();
  expect((await applied).status()).toBe(200);
  await expect(filters).toHaveAttribute('aria-expanded', 'false');
});

test('load failure is labeled injected and Retry returns to the real scoped API', async ({page}, info) => {
  await login(page);
  await page.route('**/active-encounters?*', route => route.fulfill({status:503,
    contentType:'application/json', body:JSON.stringify({error:'SERVER_ERROR', traceId:'synthetic-p3-fault'})}));
  await page.goto('/workspace/queue');
  await expect(page.getByRole('button', {name:'Thử lại', exact:true})).toBeVisible();
  await expect(page.getByRole('table')).toHaveCount(0);
  await page.screenshot({path:info.outputPath('p3-injected-load-failure.png'), fullPage:true});
  await page.unroute('**/active-encounters?*');
  await page.getByRole('button', {name:'Thử lại', exact:true}).click();
  await expect(page.getByRole('table', {name:'Lượt khám đang hoạt động'}).getByRole('row')).toHaveCount(8);
});

test('full queue pages beyond twenty and walk-in requires explicit identity verification', async ({page}, info) => {
  const api = await actor('reception');
  let walkInPatient;
  try {
    for (let index=0; index<14; index++) {
      const response = await mutate(api, 'reception', '/patients', {
        fullName:`P3 synthetic page ${index}`, dateOfBirth:'2001-01-02', sex:'UNKNOWN',
      });
      expect(response.status()).toBe(201);
      const patient = await response.json();
      if (index===13) walkInPatient=patient;
      else expect((await mutate(api, 'reception', '/check-ins', {patientId:patient.id,
        doctorId:fixture.actors.doctor, identityVerified:true})).status()).toBe(201);
    }
  } finally {await api.dispose();}
  await login(page);
  await page.goto('/workspace/queue');
  await page.getByRole('button', {name:'Tiếp nhận không hẹn', exact:true}).click();
  const dialog=page.getByRole('dialog');
  await dialog.getByRole('searchbox', {name:/Bệnh nhân/}).fill(walkInPatient.fullName);
  await dialog.getByRole('combobox', {name:/^Bệnh nhân/}).selectOption(walkInPatient.id);
  await dialog.getByRole('combobox', {name:/^Bác sĩ phụ trách/}).selectOption(fixture.actors.doctor);
  await dialog.getByRole('button', {name:'Tiếp nhận không hẹn', exact:true}).click();
  await expect(dialog.getByRole('alert')).toBeVisible();
  await dialog.getByRole('checkbox', {name:'Tôi đã đối chiếu và xác minh danh tính bệnh nhân'}).check();
  await dialog.getByRole('checkbox', {name:'Đã xác minh danh tính và tiếp nhận bệnh nhân không có lịch hẹn?'}).check();
  const created=page.waitForResponse(r => r.request().method()==='POST' && r.url().endsWith('/check-ins'));
  await dialog.getByRole('button', {name:'Tiếp nhận không hẹn', exact:true}).click();
  expect((await created).status()).toBe(201);
  await dialog.getByRole('button', {name:'Đóng', exact:true}).click();
  const table=page.getByRole('table', {name:'Lượt khám đang hoạt động'});
  await expect(table.getByRole('row')).toHaveCount(21);
  await page.getByRole('button', {name:'Trang sau', exact:true}).click();
  await expect(table.getByRole('row')).toHaveCount(2);
  await expect(table).toContainText(walkInPatient.fullName);
  await page.screenshot({path:info.outputPath('p3-full-list-second-page-walk-in.png'), fullPage:true});
  await page.getByRole('button', {name:'Trang trước', exact:true}).click();
  await expect(table.getByRole('row')).toHaveCount(21);
  // Inject a concurrent contraction of the second page, without pretending a clinical completion occurred.
  let contractions=0;
  await page.route('**/active-encounters?*', route => {
    if (new URL(route.request().url()).searchParams.get('page')==='1') {
      contractions++;
      return route.fulfill({contentType:'application/json', body:JSON.stringify({items:[], page:1, size:20, totalElements:20})});
    }
    return route.continue();
  });
  await page.getByRole('button', {name:'Trang sau', exact:true}).click();
  await expect.poll(() => contractions).toBe(1);
  await expect(page.getByText('Trang 1 / 2', {exact:true})).toBeVisible();
  await expect(table.getByRole('row')).toHaveCount(21);
  await page.unroute('**/active-encounters?*');
});
