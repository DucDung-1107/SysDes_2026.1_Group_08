import {test, expect, type Page} from '@playwright/test';
import {readFileSync} from 'node:fs';

const fixture=JSON.parse(readFileSync(process.env.MEDORA_BROWSER_FIXTURE!,'utf8'));

async function login(page:Page, username:string) {
  await page.goto('/');
  await page.getByLabel('Tên đăng nhập',{exact:true}).fill(username);
  await page.getByLabel('Mật khẩu',{exact:true}).fill(fixture.password);
  await page.getByRole('button',{name:'Đăng nhập',exact:true}).click();
  await expect(page.getByRole('button',{name:'Đăng xuất'})).toBeVisible();
}

test('duplicate work email shows field feedback, retains inputs and succeeds after correction', async ({page},testInfo) => {
  await login(page,'qa.admin');
  await page.goto('/workspace/accounts');
  await page.getByRole('button',{name:'Tạo tài khoản',exact:true}).click();
  const dialog=page.getByRole('dialog');
  await dialog.getByLabel('Tên đăng nhập',{exact:false}).fill('qa.browser.created');
  await dialog.getByLabel('Tên hiển thị',{exact:false}).fill('Synthetic browser account');
  await dialog.getByLabel('Email công việc',{exact:false}).fill('QA.NURSE@EXAMPLE.TEST');
  await dialog.getByLabel('Mật khẩu mới',{exact:false}).fill(fixture.password);
  await dialog.getByRole('checkbox',{name:/nurse/i}).check();
  const response=page.waitForResponse(response => response.url().endsWith('/accounts') && response.request().method()==='POST');
  await dialog.getByRole('button',{name:'Tạo tài khoản',exact:true}).click();
  expect((await response).status()).toBe(409);
  await expect(dialog.locator('#action-create-account-email-error')).toContainText('Email này đã được dùng');
  await expect(dialog.getByLabel('Tên hiển thị',{exact:false})).toHaveValue('Synthetic browser account');
  await expect(dialog.getByLabel('Email công việc',{exact:false})).toHaveValue('QA.NURSE@EXAMPLE.TEST');
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toHaveCount(0);
  await expect(dialog.locator('.notice.error[tabindex="-1"]')).toBeFocused();
  await dialog.getByRole('link',{name:/Email công việc: Email này đã được dùng/}).click();
  await expect(dialog.getByLabel('Email công việc',{exact:false})).toBeFocused();
  await page.screenshot({path:testInfo.outputPath('accounts-email-duplicate-retained.png'),fullPage:true});
  await dialog.getByLabel('Email công việc',{exact:false}).fill('qa.browser.created@example.test');
  const success=page.waitForResponse(response => response.url().endsWith('/accounts') && response.request().method()==='POST');
  await dialog.getByRole('button',{name:'Tạo tài khoản',exact:true}).click();
  expect((await success).status()).toBe(201);
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toBeVisible();
  await page.screenshot({path:testInfo.outputPath('accounts-email-created.png'),fullPage:true});
});

test('invalid email is rejected in the browser without a mutation', async ({page}) => {
  await login(page,'qa.admin');
  await page.goto('/workspace/accounts');
  await page.getByRole('button',{name:'Tạo tài khoản',exact:true}).click();
  const dialog=page.getByRole('dialog');
  let mutations=0;
  page.on('request',request => {if(request.url().endsWith('/accounts') && request.method()==='POST') mutations++;});
  await dialog.getByLabel('Email công việc',{exact:false}).fill('not-an-email');
  await dialog.getByRole('button',{name:'Tạo tài khoản',exact:true}).click();
  await expect(dialog.locator('#action-create-account-email-error')).toContainText('Nhập email hợp lệ');
  expect(mutations).toBe(0);
});
