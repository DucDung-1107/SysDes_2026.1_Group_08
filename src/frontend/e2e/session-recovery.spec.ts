import {test,expect,type Browser,type BrowserContext,type Page} from '@playwright/test';
import {readFileSync} from 'node:fs';

const fixture = JSON.parse(readFileSync(process.env.MEDORA_BROWSER_FIXTURE!,'utf8'));
const base = 'http://127.0.0.1:3108';
const prefix = `/api/facilities/${fixture.facilityId}`;

async function signIn(page:Page,navigate=true) {
  if (navigate) await page.goto('/');
  await page.getByLabel('Tên đăng nhập',{exact:true}).fill('qa.reception');
  await page.getByLabel('Mật khẩu',{exact:true}).fill(fixture.password);
  await page.getByRole('button',{name:'Đăng nhập',exact:true}).click();
  await expect(page.getByRole('button',{name:'Đăng xuất'})).toBeVisible();
}

async function authenticate(context:BrowserContext,name:string) {
  const csrf = await (await context.request.get(base+'/api/auth/csrf')).json();
  expect((await context.request.post(base+'/api/auth/login',{
    form:{username:`qa.${name}`,password:fixture.password},headers:{[csrf.headerName]:csrf.token},
  })).status()).toBe(204);
}

async function mutate(context:BrowserContext,name:string,path:string,data:unknown) {
  const csrf = await (await context.request.get(base+'/api/auth/csrf')).json();
  return context.request.post(base+path,{data,headers:{[csrf.headerName]:csrf.token,
    'X-Medora-Actor':fixture.actors[name],'X-Medora-Facility':fixture.facilityId}});
}

async function draft(page:Page,name:string) {
  await page.goto('/workspace/patients');
  await page.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true}).click();
  const dialog = page.getByRole('dialog');
  await dialog.getByLabel('Họ và tên',{exact:false}).fill(name);
  await dialog.getByLabel('Ngày sinh',{exact:false}).fill('02/01/2000');
  await dialog.getByRole('combobox',{name:/^Giới tính/}).selectOption('UNKNOWN');
  return dialog;
}

async function editAfterRevocation(page:Page,browser:Browser,edit=true) {
  await signIn(page);
  const response = await mutate(page.context(),'reception',prefix+'/patients',{
    fullName:`Synthetic restore ${Date.now()}`,dateOfBirth:'2000-01-02',sex:'UNKNOWN',
  });
  expect(response.status()).toBe(201);
  const patient = await response.json();
  await page.goto(`/workspace/patients?id=${patient.id}`);
  await page.getByRole('button',{name:'Cập nhật hành chính',exact:true}).click();
  if (edit) await page.getByRole('dialog').getByLabel('Họ và tên',{exact:false}).fill('Synthetic unsent correction');
  const admin = await browser.newContext();
  try {
    await authenticate(admin,'admin');
    const path = `/api/admin/facilities/${fixture.facilityId}/accounts`;
    const accounts = await (await admin.request.get(base+path,{headers:{
      'X-Medora-Actor':fixture.actors.admin,'X-Medora-Facility':fixture.facilityId,
    }})).json();
    const account = accounts.items.find((item:{id:string}) => item.id === fixture.actors.reception);
    expect((await mutate(admin,'admin',`${path}/${account.id}/revoke-sessions`,{version:account.version})).status()).toBe(200);
  } finally {await admin.close();}
  await page.getByRole('dialog').getByRole('button',{name:'Cập nhật hành chính',exact:true}).click();
  await expect(page.getByRole('button',{name:'Đăng nhập',exact:true})).toBeVisible();
  await signIn(page,false);
  await expect(page.getByRole('button',{name:'Khôi phục bản nháp',exact:true})).toBeVisible();
  return `${prefix}/patients/${patient.id}`;
}

test('logout hides PHI immediately and a delayed real revocation survives pagehide and focus events',async ({page,context}) => {
  await signIn(page);
  await page.goto('/workspace/patients');
  let release!:() => void;
  const held = new Promise<void>(resolve => {release=resolve;});
  let requests = 0;
  await page.route('**/api/auth/logout',async route => {
    requests++;
    const response = await route.fetch();
    expect(response.status()).toBe(204);
    await held;
    await route.fulfill({response});
  });
  try {
    await page.getByRole('button',{name:'Đăng xuất'}).click();
    await expect(page.locator('.app-shell')).toHaveCount(0);
    await expect(page.getByRole('button',{name:'Đăng nhập',exact:true})).toBeDisabled();
    await page.evaluate(() => {
      window.dispatchEvent(new PageTransitionEvent('pagehide'));
      document.dispatchEvent(new Event('visibilitychange'));
    });
    await expect.poll(async () => (await context.request.get(base+'/api/auth/me')).status()).toBe(401);
    expect(requests).toBe(1);
  } finally {release();}
  await expect(page.getByRole('button',{name:'Đăng nhập',exact:true})).toBeEnabled();
});

test('same-identity focus validation preserves a transmitted mutation and its draft',async ({page}) => {
  await signIn(page);
  const dialog = await draft(page,'Synthetic focus during commit');
  let release!:() => void;
  const held = new Promise<void>(resolve => {release=resolve;});
  let committed = false;
  let requests = 0;
  await page.route('**/api/facilities/*/patients',async route => {
    if (route.request().method() !== 'POST') return route.continue();
    requests++;
    const response = await route.fetch();
    expect(response.status()).toBe(201);
    committed = true;
    await held;
    await route.fulfill({response});
  });
  try {
    await dialog.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true}).click();
    await expect.poll(() => committed).toBe(true);
    await page.evaluate(() => {
      Object.defineProperty(document,'visibilityState',{configurable:true,get:() => 'hidden'});
      document.dispatchEvent(new Event('visibilitychange'));
    });
    await expect(dialog).toBeHidden();
    const permissions = page.waitForResponse(response => response.url().includes('/api/auth/permissions?'));
    await page.evaluate(() => {
      Object.defineProperty(document,'visibilityState',{configurable:true,get:() => 'visible'});
      document.dispatchEvent(new Event('visibilitychange'));
    });
    expect((await permissions).status()).toBe(200);
    await expect(dialog.getByLabel('Họ và tên',{exact:false})).toHaveValue('Synthetic focus during commit');
  } finally {release();}
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toBeVisible();
  expect(requests).toBe(1);
  await expect(dialog.getByText('Chưa xác định được kết quả.',{exact:false})).toHaveCount(0);
});

test('a late focus validation cannot reveal a tab that became hidden while awaiting permissions',async ({page}) => {
  await signIn(page);
  const dialog = await draft(page,'Synthetic hidden-tab canary');
  let release!:() => void;
  const held = new Promise<void>(resolve => {release=resolve;});
  let fetched = false;
  await page.route('**/api/auth/permissions?*',async route => {
    const response = await route.fetch();
    expect(response.status()).toBe(200);
    fetched = true;
    await held;
    await route.fulfill({response});
  });
  const refreshed = page.waitForResponse(response => response.url().includes('/api/auth/permissions?'));
  try {
    await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
    await expect.poll(() => fetched).toBe(true);
    await page.evaluate(() => {
      Object.defineProperty(document,'visibilityState',{configurable:true,get:() => 'hidden'});
      document.dispatchEvent(new Event('visibilitychange'));
    });
  } finally {release();}
  await refreshed;
  await page.evaluate(() => new Promise<void>(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve()))));
  await expect(dialog).toBeHidden();
});

test('an injected permission change unmounts local forms even when the current module stays allowed',async ({page}) => {
  await signIn(page);
  await draft(page,'Synthetic revoked permission draft');
  await page.route('**/api/auth/permissions?*',async route => {
    const response = await route.fetch();
    const permissions:string[] = await response.json();
    expect(permissions).toContain('queue.read');
    await route.fulfill({response,json:permissions.filter(permission => permission !== 'queue.read')});
  });
  const refreshed = page.waitForResponse(response => response.url().includes('/api/auth/permissions?'));
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  await refreshed;
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await page.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true}).click();
  await expect(page.getByRole('dialog').getByLabel('Họ và tên',{exact:false})).toHaveValue('');
});

test('a real changed cookie identity is rejected before installing its scoped request context',async ({page,context}) => {
  await signIn(page);
  await draft(page,'Synthetic old actor private draft');
  await authenticate(context,'admin');
  let permissionRequests = 0;
  page.on('request',request => {if (request.url().includes('/api/auth/permissions?')) permissionRequests++;});
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  await expect(page.getByRole('button',{name:'Đăng nhập',exact:true})).toBeVisible();
  expect(permissionRequests).toBe(0);
  await expect(page.locator('.app-shell')).toHaveCount(0);
  await expect(page.getByRole('dialog')).toHaveCount(0);
});

test('an injected transient read failure preserves a quarantined edit for explicit retry',async ({page,browser}) => {
  const path = await editAfterRevocation(page,browser);
  await page.route(`**${path}`,route => route.fulfill({status:503,json:{error:'TEMPORARY_TEST_FAILURE'}}),{times:1});
  await page.getByRole('button',{name:'Khôi phục bản nháp',exact:true}).click();
  await expect(page.locator('.notice.error')).toContainText('Máy chủ');
  await expect(page.getByRole('button',{name:'Khôi phục bản nháp',exact:true})).toBeEnabled();
  await page.getByRole('button',{name:'Khôi phục bản nháp',exact:true}).click();
  await expect(page.getByRole('dialog').getByLabel('Họ và tên',{exact:false})).toHaveValue('Synthetic unsent correction');
});

test('access invalidation during a delayed restore cannot resurrect the previous draft',async ({page,browser}) => {
  const path = await editAfterRevocation(page,browser);
  let release!:() => void;
  const held = new Promise<void>(resolve => {release=resolve;});
  let fetched = false;
  await page.route(`**${path}`,async route => {
    const response = await route.fetch();
    expect(response.status()).toBe(200);
    fetched = true;
    await held;
    await route.fulfill({response});
  });
  try {
    await page.getByRole('button',{name:'Khôi phục bản nháp',exact:true}).click();
    await expect.poll(() => fetched).toBe(true);
    // Inject the same access-loss event emitted by a real scoped403 in api.ts.
    await page.evaluate(() => window.dispatchEvent(new CustomEvent('medora:identity-loss',{detail:'access'})));
    await expect(page.getByRole('button',{name:'Đăng nhập',exact:true})).toBeVisible();
  } finally {release();}
  await signIn(page,false);
  await expect(page.getByRole('button',{name:'Khôi phục bản nháp',exact:true})).toHaveCount(0);
  await expect(page.getByRole('dialog')).toHaveCount(0);
});

test('disabled facility metadata never starts a scoped permissions request',async ({page}) => {
  let permissionRequests = 0;
  page.on('request',request => {if (request.url().includes('/api/auth/permissions?')) permissionRequests++;});
  await page.route('**/api/auth/me',async route => {
    const response = await route.fetch();
    if (response.status() !== 200) return route.fulfill({response});
    const user = await response.json();
    await route.fulfill({response,json:{...user,facilities:user.facilities.map((choice:object) => ({...choice,enabled:false}))}});
  });
  await signIn(page);
  await expect(page.locator('.no-facility')).toBeVisible();
  expect(permissionRequests).toBe(0);
});

test('real navigation away and Back clears the previous page draft',async ({page},info) => {
  await page.addInitScript(() => window.addEventListener('pageshow',event => {
    (window as Window & {qaPersisted?:boolean}).qaPersisted = event.persisted;
  }));
  await signIn(page);
  await draft(page,'Synthetic navigation snapshot canary');
  await page.goto('about:blank');
  await page.goBack();
  await expect(page.getByRole('button',{name:'Đăng xuất'})).toBeVisible();
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(page.getByRole('button',{name:'Khôi phục bản nháp',exact:true})).toHaveCount(0);
  const persisted = await page.evaluate(() => (window as Window & {qaPersisted?:boolean}).qaPersisted ?? false);
  await info.attach('actual-back-navigation',{body:JSON.stringify({persisted}),contentType:'application/json'});
});

test('a committed patient with a truncated response stays uncertain and can be explicitly dismissed without resend',async ({page,context}) => {
  await signIn(page);
  const name='Synthetic truncated response canary';
  const dialog=await draft(page,name);
  let writes=0;
  let committedId='';
  await page.route('**/api/facilities/*/patients',async route => {
    if (route.request().method() !== 'POST') return route.continue();
    writes++;
    const response=await route.fetch();
    expect(response.status()).toBe(201);
    committedId=(await response.json()).id;
    // Inject corruption only after a real successful API transaction.
    await route.fulfill({response,body:'{truncated'});
  });
  await dialog.getByRole('button',{name:'Tạo hồ sơ bệnh nhân',exact:true}).click();
  await expect(dialog.getByText('Chưa xác định được kết quả.',{exact:false})).toBeVisible();
  await expect(dialog.getByText('Máy chủ đã xác nhận yêu cầu.',{exact:true})).toHaveCount(0);
  await expect(dialog.getByRole('button',{name:'Hủy',exact:true})).toBeDisabled();
  page.once('dialog',confirmation => confirmation.accept());
  await dialog.getByRole('button',{name:'Đóng để kiểm tra riêng',exact:true}).click();
  await expect(page.getByRole('dialog')).toHaveCount(0);
  const found=await mutate(context,'reception',prefix+'/patients/search',{q:name,page:0,size:20});
  expect(found.status()).toBe(200);
  expect((await found.json()).items.map((patient:{id:string}) => patient.id)).toEqual([committedId]);
  expect(writes).toBe(1);
});

test('Escape, X and footer cancel each ask once when closing a dirty form',async ({page}) => {
  await signIn(page);
  let confirmations=0;
  page.on('dialog',confirmation => {
    expect(confirmation.type()).toBe('confirm');
    confirmations++;
    void confirmation.accept();
  });
  for (const method of ['Escape','X','Cancel']) {
    const dialog=await draft(page,`Synthetic close once ${method}`);
    if (method==='Escape') await page.keyboard.press('Escape');
    else if (method==='X') await dialog.getByRole('button',{name:'Đóng biểu mẫu',exact:true}).click();
    else await dialog.getByRole('button',{name:'Hủy',exact:true}).click();
    await expect(page.getByRole('dialog')).toHaveCount(0);
  }
  expect(confirmations).toBe(3);
});

test('reference dependencies block unscoped reads and keyboard search preserves the selected identity',async ({page}) => {
  await signIn(page);
  let serviceReads=0;
  let roomReads=0;
  page.on('request',request => {
    if (request.url().includes('/scheduling-references/services?')) serviceReads++;
    if (request.url().includes('/scheduling-references/rooms?')) roomReads++;
  });
  await page.goto('/workspace/appointments');
  await page.getByRole('button',{name:'Tạo lịch hẹn',exact:true}).click();
  const dialog=page.getByRole('dialog');
  const doctor=dialog.getByRole('combobox',{name:/^Bác sĩ phụ trách/});
  const service=dialog.getByRole('combobox',{name:/^Dịch vụ khám/});
  const room=dialog.getByRole('combobox',{name:/^Phòng/});
  await expect(service).toBeDisabled();
  await expect(room).toBeDisabled();
  expect(serviceReads).toBe(0);
  expect(roomReads).toBe(0);
  await expect(doctor.locator(`option[value="${fixture.actors.doctor}"]`)).toHaveCount(1);
  await doctor.selectOption(fixture.actors.doctor);
  await expect(service.locator(`option[value="${fixture.serviceId}"]`)).toHaveCount(1);
  await service.selectOption(fixture.serviceId);
  await expect(room.locator(`option[value="${fixture.roomId}"]`)).toHaveCount(1);
  await room.selectOption(fixture.roomId);
  let release!:() => void;
  const held=new Promise<void>(resolve => {release=resolve;});
  await page.route('**/scheduling-references/staff/search',async route => {
    const response=await route.fetch();
    await held;
    await route.fulfill({response});
  });
  try {
    const search=dialog.getByRole('searchbox',{name:/Bác sĩ phụ trách/});
    await search.fill('No matching synthetic staff');
    await expect(doctor).toBeDisabled();
    await expect(doctor).toHaveValue(fixture.actors.doctor);
    release();
    await expect(doctor).toBeEnabled();
    await search.focus();
    await search.press('Tab');
    await expect(doctor).toBeFocused();
    await expect(doctor).toHaveValue(fixture.actors.doctor);
    await search.fill('');
    await expect(service).toHaveValue(fixture.serviceId);
    await expect(room).toHaveValue(fixture.roomId);
  } finally {release();}
});

test('a prefilled submission rejected401 is quarantined even when no field was edited',async ({page,browser}) => {
  await editAfterRevocation(page,browser,false);
  await page.getByRole('button',{name:'Khôi phục bản nháp',exact:true}).click();
  await expect(page.getByRole('dialog').getByLabel('Họ và tên',{exact:false})).toHaveValue(/^Synthetic restore /);
});

for (const openForm of [false,true]) {
  test(`a real nurse assignment withdrawal clears ${openForm ? 'a pristine clinical form' : 'cached detail'} after focus revalidation`,async ({page,browser,context}) => {
    await signIn(page);
    const name=`Synthetic withdrawn nurse ${openForm ? 'form' : 'detail'} assignment`;
    const patientResponse=await mutate(context,'reception',prefix+'/patients',{
      fullName:name,dateOfBirth:'2000-01-02',sex:'UNKNOWN',
    });
    expect(patientResponse.status()).toBe(201);
    const patient=await patientResponse.json();
    const visitResponse=await mutate(context,'reception',prefix+'/check-ins',{
      patientId:patient.id,doctorId:fixture.actors.doctor,nurseId:fixture.actors.nurse,identityVerified:true,
    });
    expect(visitResponse.status()).toBe(201);
    const encounter=await visitResponse.json();
    await authenticate(context,'nurse');
    await page.goto(`/workspace/encounters?id=${encounter.id}`);
    await expect(page.locator('.detail-panel')).toContainText(name);
    if (openForm) {
      await page.getByRole('tab',{name:'Tiền sử / dị ứng',exact:true}).click();
      await page.getByRole('button',{name:'Ghi tiền sử / dị ứng',exact:true}).click();
    }
    const reception=await browser.newContext();
    try {
      await authenticate(reception,'reception');
      const csrf=await (await reception.request.get(base+'/api/auth/csrf')).json();
      expect((await reception.request.put(base+prefix+`/encounters/${encounter.id}/nurse`,{
        headers:{[csrf.headerName]:csrf.token,'X-Medora-Actor':fixture.actors.reception,'X-Medora-Facility':fixture.facilityId},
        data:{nurseId:null,version:encounter.version},
      })).status()).toBe(200);
    } finally {await reception.close();}
    // Prove the actual server denies this now, independently of the browser's cache.
    expect((await context.request.get(base+prefix+`/encounters/${encounter.id}`,{
      headers:{'X-Medora-Actor':fixture.actors.nurse,'X-Medora-Facility':fixture.facilityId},
    })).status()).toBe(403);
    let release:() => void=() => {};
    let fetched=false;
    if (openForm) {
      const held=new Promise<void>(resolve => {release=resolve;});
      await page.route(`**${prefix}/encounters/${encounter.id}`,async route => {
        const response=await route.fetch();
        expect(response.status()).toBe(403);
        fetched=true;
        await held;
        await route.fulfill({response});
      });
    }
    const permissions=page.waitForResponse(response => response.url().includes('/api/auth/permissions?'));
    try {
      await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
      expect((await permissions).status()).toBe(200);
      if (openForm) {
        await expect.poll(() => fetched).toBe(true);
        await expect(page.locator('dialog')).toHaveCount(1);
        await expect(page.locator('dialog')).toBeHidden();
      }
    } finally {release();}
    await expect(page.locator('body')).not.toContainText(name);
    await expect(page.getByRole('button',{name:'Đăng nhập',exact:true})).toBeVisible();
  });
}
