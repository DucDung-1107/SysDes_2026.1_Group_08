import {test, expect, type Page, type Locator} from '@playwright/test';
import {readFileSync} from 'node:fs';
import {localDateTime,displayDateInput} from '../src/lib/contracts';
const clinicTime=(value:string)=>displayDateInput(localDateTime(value),true);

const fixture=JSON.parse(readFileSync(process.env.MEDORA_BROWSER_FIXTURE!,'utf8'));

async function login(page:Page) {
  await page.goto('/');
  await page.getByLabel('Tên đăng nhập',{exact:true}).fill('qa.reception');
  await page.getByLabel('Mật khẩu',{exact:true}).fill(fixture.password);
  await page.getByRole('button',{name:'Đăng nhập',exact:true}).click();
  await expect(page.getByRole('button',{name:'Đăng xuất'})).toBeVisible();
}

async function patientForm(page:Page, name:string):Promise<Locator> {
  await page.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true}).click();
  const dialog=page.getByRole('dialog');
  await dialog.getByLabel('Họ và tên',{exact:false}).fill(name);
  await dialog.getByLabel('Ngày sinh',{exact:false}).fill('02/01/2000');
  await dialog.getByRole('combobox',{name:/^Giới tính/}).selectOption('UNKNOWN');
  return dialog;
}

async function createPatient(page:Page, name:string) {
  await page.goto('/workspace/patients');
  const dialog=await patientForm(page,name);
  const response=page.waitForResponse(response => response.url().endsWith('/patients') && response.request().method()==='POST');
  await dialog.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true}).click();
  const result=await response;
  expect(result.status()).toBe(201);
  const patient=await result.json();
  expect(patient.code).toMatch(/^BN-QA-UAT-\d{4}-\d{6}$/);
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toBeVisible();
  await dialog.getByRole('button',{name:'Đóng',exact:true}).click();
  return patient;
}

async function bookingForm(page:Page, name:string):Promise<Locator> {
  await page.getByRole('button',{name:'Tạo lịch hẹn',exact:true}).click();
  const dialog=page.getByRole('dialog');
  const patient=dialog.getByRole('combobox',{name:/^Bệnh nhân/});
  await dialog.getByRole('searchbox',{name:/Bệnh nhân/}).fill(name);
  await expect(patient.locator('option').filter({hasText:name})).toHaveCount(1);
  const patientValue=await patient.locator('option').filter({hasText:name}).getAttribute('value');
  await patient.selectOption(patientValue!);
  await expect(dialog.locator('input[name="providerId"]')).toHaveCount(0);
  const doctor=dialog.getByRole('combobox',{name:/^Bác sĩ phụ trách/});
  await expect(doctor.locator('option').filter({hasText:'qa.doctor'})).toHaveCount(1);
  await doctor.selectOption({label:'Synthetic doctor · qa.doctor'});
  const service=dialog.getByRole('combobox',{name:/^Dịch vụ khám/});
  await expect(service.locator('option').filter({hasText:'QA consultation · KHAM'})).toHaveCount(1);
  await service.selectOption({label:'QA consultation · KHAM'});
  const room=dialog.getByRole('combobox',{name:/^Phòng/});
  await expect(room.locator('option').filter({hasText:'P101'})).toHaveCount(1);
  await room.selectOption({label:'QA consultation room · P101'});
  await dialog.getByLabel('Bắt đầu khám',{exact:false}).fill(clinicTime(fixture.startsAt));
  return dialog;
}

test('possible duplicate can be inspected inside the retained draft without automatic identity acknowledgement', async ({page},testInfo) => {
  await login(page);
  await createPatient(page,'Synthetic duplicate candidate');
  const dialog=await patientForm(page,'Synthetic duplicate candidate');
  const rejected=page.waitForResponse(response => response.url().endsWith('/patients') && response.request().method()==='POST');
  await dialog.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true}).click();
  expect((await rejected).status()).toBe(409);
  await dialog.getByRole('button',{name:'Xem hồ sơ nghi trùng'}).click();
  await expect(dialog.getByRole('table',{name:'Hồ sơ cần đối chiếu'})).toContainText('Synthetic duplicate candidate');
  await expect(dialog.getByLabel('Họ và tên',{exact:false})).toHaveValue('Synthetic duplicate candidate');
  await expect(dialog.getByRole('checkbox',{name:'Đã xem xét các hồ sơ nghi trùng'})).not.toBeChecked();
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toHaveCount(0);
  await page.screenshot({path:testInfo.outputPath('patients-duplicate-review-retains-draft.png'),fullPage:true});
});

test('readable references support booking and a slot conflict retains the complete draft', async ({page},testInfo) => {
  await login(page);
  const name='Synthetic appointment patient';
  await createPatient(page,name);
  await page.goto('/workspace/appointments');
  let dialog=await bookingForm(page,name);
  const doctor=dialog.getByRole('combobox',{name:/^Bác sĩ phụ trách/});
  await doctor.selectOption('');
  await expect(dialog.getByRole('combobox',{name:/^Dịch vụ khám/})).toHaveValue('');
  await expect(dialog.getByRole('combobox',{name:/^Phòng/})).toHaveValue('');
  await expect(dialog.getByLabel('Bắt đầu khám',{exact:false})).toHaveValue(clinicTime(fixture.startsAt));
  await doctor.selectOption({label:'Synthetic doctor · qa.doctor'});
  const service=dialog.getByRole('combobox',{name:/^Dịch vụ khám/});
  await expect(service.locator('option').filter({hasText:'KHAM'})).toHaveCount(1);
  await service.selectOption({label:'QA consultation · KHAM'});
  const room=dialog.getByRole('combobox',{name:/^Phòng/});
  await expect(room.locator('option').filter({hasText:'P101'})).toHaveCount(1);
  await room.selectOption({label:'QA consultation room · P101'});
  const booked=page.waitForResponse(response => response.url().endsWith('/appointments') && response.request().method()==='POST');
  await dialog.getByRole('button',{name:'Tạo lịch hẹn',exact:true}).click();
  const result=await booked;
  expect(result.status()).toBe(201);
  const appointment=await result.json();
  expect(appointment.code).toMatch(/^LH-QA-UAT-\d{4}-\d{6}$/);
  await expect(dialog.getByText(appointment.code,{exact:true})).toBeVisible();
  expect(await dialog.locator('.record-details').first().innerText()).not.toMatch(/[0-9a-f]{8}-[0-9a-f]{4}-/i);
  await page.screenshot({path:testInfo.outputPath('appointments-readable-reference-created.png'),fullPage:true});
  await dialog.getByRole('button',{name:'Đóng',exact:true}).click();
  dialog=await bookingForm(page,name);
  const conflict=page.waitForResponse(response => response.url().endsWith('/appointments') && response.request().method()==='POST');
  await dialog.getByRole('button',{name:'Tạo lịch hẹn',exact:true}).click();
  expect((await conflict).status()).toBe(409);
  await expect(dialog.getByRole('alert')).toContainText('Khung giờ vừa được đặt');
  await expect(dialog.getByLabel('Bắt đầu khám',{exact:false})).toHaveValue(clinicTime(fixture.startsAt));
  await expect(dialog.getByRole('combobox',{name:/^Bệnh nhân/})).not.toHaveValue('');
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toHaveCount(0);
  await page.screenshot({path:testInfo.outputPath('appointments-slot-conflict-retains-draft.png'),fullPage:true});
});

test('booking the second available slot submits that exact slot and preserves its room', async ({page},testInfo) => {
  await login(page);
  const name='Synthetic second-slot patient';
  await createPatient(page,name);
  await page.goto('/workspace/availability');
  const filters=page.locator('.filters form');
  await filters.getByRole('combobox',{name:/^Bác sĩ phụ trách/}).selectOption({label:'Synthetic doctor · qa.doctor'});
  const service=filters.getByRole('combobox',{name:/^Dịch vụ khám/});
  await expect(service.locator('option').filter({hasText:'KHAM'})).toHaveCount(1);
  await service.selectOption({label:'QA consultation · KHAM'});
  const room=filters.getByRole('combobox',{name:/^Phòng/});
  await expect(room.locator('option').filter({hasText:'P101'})).toHaveCount(1);
  await room.selectOption({label:'QA consultation room · P101'});
  const roomId=await room.inputValue();
  const from=new Date(Date.parse(fixture.startsAt)+3600_000);
  const to=new Date(from.getTime()+7200_000);
  await filters.getByLabel('Từ thời điểm',{exact:false}).fill(clinicTime(from.toISOString()));
  await filters.getByLabel('Đến trước thời điểm',{exact:false}).fill(clinicTime(to.toISOString()));
  const availability=page.waitForResponse(response=>response.url().includes(`/api/facilities/${fixture.facilityId}/availability?`) && response.request().method()==='GET');
  await filters.getByRole('button',{name:'Áp dụng bộ lọc'}).click();
  const response=await availability;
  expect(response.status()).toBe(200);
  const slots=await response.json();
  expect(slots.length).toBeGreaterThan(1);
  expect(slots[1].startsAt).not.toBe(slots[0].startsAt);
  await page.getByRole('button',{name:'Bộ lọc',exact:true}).click();
  await expect(room).toHaveValue(roomId);
  await page.getByRole('button',{name:/^Chi tiết/}).nth(1).click();
  await page.getByRole('button',{name:'Đặt khung giờ',exact:true}).click();
  const dialog=page.getByRole('dialog');
  await expect(dialog.getByLabel('Bắt đầu khám',{exact:false})).toHaveValue(clinicTime(slots[1].startsAt));
  await expect(dialog.getByRole('combobox',{name:/^Phòng/})).toHaveValue(roomId);
  const patient=dialog.getByRole('combobox',{name:/^Bệnh nhân/});
  await dialog.getByRole('searchbox',{name:/Bệnh nhân/}).fill(name);
  await expect(patient.locator('option').filter({hasText:name})).toHaveCount(1);
  await patient.selectOption((await patient.locator('option').filter({hasText:name}).getAttribute('value'))!);
  const booking=page.waitForResponse(response=>response.url().endsWith('/appointments') && response.request().method()==='POST');
  await dialog.getByRole('button',{name:'Đặt khung giờ',exact:true}).click();
  const saved=await booking;
  expect(saved.status()).toBe(201);
  expect(saved.request().postDataJSON().startsAt).toBe(new Date(slots[1].startsAt).toISOString());
  const appointment=await saved.json();
  expect(new Date(appointment.startsAt).toISOString()).toBe(new Date(slots[1].startsAt).toISOString());
  expect(appointment.roomId).toBe(roomId);
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toBeVisible();
  await expect(page.getByRole('button',{name:'Tải lại',exact:true})).toBeEnabled();
  await expect(dialog).toBeVisible();
  expect(await dialog.evaluate(element=>element.matches(':modal'))).toBe(true);
  await dialog.screenshot({path:testInfo.outputPath('availability-second-slot-booked.png'),animations:'disabled'});
});
