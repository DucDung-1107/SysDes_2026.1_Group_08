import {defineConfig, devices} from '@playwright/test';
import {readFileSync} from 'node:fs';

const file=process.env.MEDORA_BROWSER_FIXTURE;
if (!file) throw new Error('Run through src/scripts/browser-tests.mjs with the isolated fixture server');
const fixture=JSON.parse(readFileSync(file,'utf8'));
if (fixture.kind!=='isolated-synthetic-browser-fixture' || !/^http:\/\/127\.0\.0\.1:\d+$/.test(fixture.apiOrigin)) {
  throw new Error('Browser tests require an isolated loopback fixture');
}

export default defineConfig({
  testDir:'./e2e',
  testIgnore:process.env.MEDORA_UAT_CAPTURE === 'true' ? undefined : '**/uat-screenshots.spec.ts',
  fullyParallel:false,
  workers:1,
  retries:0,
  timeout:45_000,
  globalTimeout:360_000,
  reporter:[['list'],['json',{outputFile:'../.test-results/browser/results.json'}]],
  outputDir:'../.test-results/browser/artifacts',
  use:{...devices['Desktop Chrome'],timezoneId:'UTC',baseURL:'http://127.0.0.1:3108',trace:'retain-on-failure',screenshot:'only-on-failure'},
  webServer:{
    command:'npm run dev -- --port 3108',
    url:'http://127.0.0.1:3108',
    reuseExistingServer:false,
    timeout:60_000,
    env:{MEDORA_API_ORIGIN:fixture.apiOrigin},
  },
});
