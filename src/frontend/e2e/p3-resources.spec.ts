import {test, expect, type Page} from '@playwright/test';
import {readFileSync} from 'node:fs';
import {displayDateInput, localDateTime} from '../src/lib/contracts';

const fixture=JSON.parse(readFileSync(process.env.MEDORA_BROWSER_FIXTURE!, 'utf8'));
async function login(page:Page) {
  await page.goto('/');
  await page.getByLabel('Tên đăng nhập', {exact:true}).fill('qa.admin');
  await page.getByLabel('Mật khẩu', {exact:true}).fill(fixture.password);
  await page.getByRole('button', {name:'Đăng nhập', exact:true}).click();
  await expect(page.getByRole('button', {name:'Đăng xuất'})).toBeVisible();
}
async function save(page:Page, path:string, label:string, status:number) {
  const response=page.waitForResponse(r => r.url().endsWith(path) && ['POST','PUT'].includes(r.request().method()));
  await page.getByRole('dialog').getByRole('button', {name:label, exact:true}).click();
  const result=await response;
  expect(result.status()).toBe(status);
  return result;
}
async function close(page:Page) {
  await page.getByRole('dialog').getByRole('button', {name:'Đóng', exact:true}).click();
}

test('room, service, requirements, shift and capability forms use real API and retain rejected drafts', async ({page}, info) => {
  test.setTimeout(90_000);
  await login(page);
  await page.goto('/workspace/rooms');
  await page.getByRole('button', {name:'Thêm phòng', exact:true}).click();
  let dialog=page.getByRole('dialog');
  await dialog.getByLabel('Mã phòng', {exact:false}).fill('P3_RESOURCE');
  await dialog.getByLabel('Tên phòng', {exact:false}).fill('P3 synthetic equipment room');
  await dialog.getByLabel('Loại phòng', {exact:false}).fill('CONSULTATION');
  await dialog.getByLabel('Thiết bị', {exact:false}).fill('ECG');
  const room=await (await save(page, '/rooms', 'Thêm phòng', 201)).json();
  await page.screenshot({path:info.outputPath('p3-room-created.png'), fullPage:true});
  await close(page);
  await page.getByRole('row').filter({hasText:'P3_RESOURCE'}).getByRole('button').click();
  await page.getByRole('button', {name:'Cập nhật phòng', exact:true}).click();
  dialog=page.getByRole('dialog');
  await dialog.getByRole('checkbox', {name:'Cho phép sử dụng'}).uncheck();
  await save(page, `/rooms/${room.id}`, 'Cập nhật phòng', 200);
  await close(page);
  await expect(page.locator('.detail-panel')).toContainText('Không');
  await page.getByRole('button', {name:'Cập nhật phòng', exact:true}).click();
  await page.getByRole('dialog').getByRole('checkbox', {name:'Cho phép sử dụng'}).check();
  await save(page, `/rooms/${room.id}`, 'Cập nhật phòng', 200);
  await close(page);

  await page.goto('/workspace/services');
  await page.getByRole('button', {name:'Thêm dịch vụ', exact:true}).click();
  dialog=page.getByRole('dialog');
  await dialog.getByLabel('Mã dịch vụ', {exact:false}).fill('P3_SERVICE');
  await dialog.getByLabel('Tên dịch vụ', {exact:false}).fill('P3 synthetic equipment service');
  await dialog.getByLabel('Thời lượng khám (phút)', {exact:false}).fill('20');
  const service=await (await save(page, '/services', 'Thêm dịch vụ', 201)).json();
  await close(page);
  await page.getByRole('row').filter({hasText:'P3_SERVICE'}).getByRole('button').click();
  await page.getByRole('button', {name:'Cập nhật dịch vụ', exact:true}).click();
  await page.getByRole('dialog').getByLabel('Thời lượng khám (phút)', {exact:false}).fill('30');
  await save(page, `/services/${service.id}`, 'Cập nhật dịch vụ', 200);
  await close(page);
  await page.getByRole('button', {name:'Yêu cầu phòng và thiết bị', exact:true}).click();
  dialog=page.getByRole('dialog');
  await dialog.getByLabel('Loại phòng yêu cầu', {exact:false}).fill('CONSULTATION');
  await dialog.getByLabel('Thiết bị yêu cầu', {exact:false}).fill('ECG');
  await save(page, `/services/${service.id}/requirements`, 'Yêu cầu phòng và thiết bị', 200);
  await page.screenshot({path:info.outputPath('p3-service-requirements.png'), fullPage:true});
  await close(page);

  await page.goto('/workspace/provider-services');
  await page.getByRole('button', {name:'Bổ sung năng lực', exact:true}).click();
  dialog=page.getByRole('dialog');
  await dialog.getByRole('combobox', {name:/^Bác sĩ hoặc kỹ thuật viên/}).selectOption(fixture.actors.doctor);
  await dialog.getByRole('combobox', {name:/^Dịch vụ khám/}).selectOption(service.id);
  await save(page, '/provider-services', 'Bổ sung năng lực', 204);
  await page.screenshot({path:info.outputPath('p3-capability-created.png'), fullPage:true});
  await close(page);
  await page.getByRole('button', {name:'Bổ sung năng lực', exact:true}).click();
  dialog=page.getByRole('dialog');
  await dialog.getByRole('combobox', {name:/^Bác sĩ hoặc kỹ thuật viên/}).selectOption(fixture.actors.doctor);
  await dialog.getByRole('combobox', {name:/^Dịch vụ khám/}).selectOption(service.id);
  await save(page, '/provider-services', 'Bổ sung năng lực', 409);
  await expect(dialog.getByRole('combobox', {name:/^Dịch vụ khám/})).toHaveValue(service.id);
  await page.screenshot({path:info.outputPath('p3-capability-duplicate-retains-form.png'), fullPage:true});
  page.once('dialog', confirmation => confirmation.accept());
  await dialog.getByRole('button', {name:'Hủy', exact:true}).click();

  await page.goto('/workspace/staff-schedules');
  await page.getByRole('button', {name:'Thêm ca làm hoặc nghỉ', exact:true}).click();
  dialog=page.getByRole('dialog');
  await dialog.getByRole('combobox', {name:/^Nhân sự/}).selectOption(fixture.actors.doctor);
  await dialog.getByRole('combobox', {name:/^Loại thời gian/}).selectOption('WORK');
  const from=new Date(Date.parse(fixture.startsAt)+2*86400000);
  await dialog.getByLabel('Bắt đầu', {exact:false}).fill(displayDateInput(localDateTime(from.toISOString()), true));
  await dialog.getByLabel('Kết thúc', {exact:false}).fill(displayDateInput(localDateTime(new Date(from.getTime()+3600000).toISOString()), true));
  await save(page, '/staff-schedules', 'Thêm ca làm hoặc nghỉ', 201);
  await page.screenshot({path:info.outputPath('p3-staff-shift-created.png'), fullPage:true});
  await close(page);
  await page.goto('/workspace/queue');
  await expect(page.getByText('Bạn không có quyền xem hàng đợi này', {exact:true})).toBeVisible();
  await expect(page.getByRole('table')).toHaveCount(0);
  await page.screenshot({path:info.outputPath('p3-queue-role-denied.png'), fullPage:true});
});
