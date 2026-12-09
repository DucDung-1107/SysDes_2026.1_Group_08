import {spawn} from 'node:child_process';
import {readFile, writeFile, access} from 'node:fs/promises';
import {openSync, closeSync} from 'node:fs';
import {randomUUID} from 'node:crypto';
import {fileURLToPath} from 'node:url';
import path from 'node:path';

const backend=fileURLToPath(new URL('../backend/',import.meta.url));
const frontend=fileURLToPath(new URL('../frontend/',import.meta.url));
const dependencies=(await readFile(path.join(backend,'target/test-classpath.txt'),'utf8')).trim();
const classpath=[path.join(backend,'target/test-classes'),path.join(backend,'target/classes'),dependencies].join(path.delimiter);
const java=process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME,'bin','java') : 'java';
const runId=randomUUID();
const fixturePath=path.join(backend,'target',`browser-fixture-${runId}.json`);
const logPath=path.join(backend,'target',`browser-fixture-${runId}.log`);
const log=openSync(logPath,'w');
const server=spawn(java,['-cp',classpath,'vn.medora.api.BrowserFixtureServer',fixturePath,runId],
  {cwd:backend,windowsHide:true,stdio:['ignore',log,log]});
const serverExit=new Promise(resolve => server.once('exit',resolve));
let serverFailure;
server.once('error',error => {serverFailure=error;});
let fixture;
try {
  const deadline=Date.now()+120_000;
  while (Date.now()<deadline) {
    if (serverFailure) throw serverFailure;
    if (server.exitCode!==null) throw new Error(`Fixture server exited. Inspect ${logPath}`);
    try {await access(fixturePath);break;} catch {await new Promise(resolve => setTimeout(resolve,200));}
  }
  fixture=JSON.parse(await readFile(fixturePath,'utf8'));
  if (fixture.kind!=='isolated-synthetic-browser-fixture') throw new Error('Unexpected fixture type');
  const runner=spawn(process.execPath,[path.join(frontend,'node_modules/@playwright/test/cli.js'),'test',...process.argv.slice(2)],{
    cwd:frontend,windowsHide:true,stdio:'inherit',
    env:{...process.env,MEDORA_BROWSER_FIXTURE:fixturePath,MEDORA_API_ORIGIN:fixture.apiOrigin},
  });
  process.exitCode=await new Promise((resolve,reject) => {runner.once('error',reject);runner.once('exit',code => resolve(code??1));});
} finally {
  // The marker also stops a slow fixture that becomes ready after our timeout.
  await writeFile(`${fixturePath}.stop`,runId);
  await Promise.race([serverExit,new Promise(resolve => setTimeout(resolve,15_000))]);
  closeSync(log);
  if (server.exitCode===null) console.error(`Fixture server still stopping; watchdog expires in 20 minutes. Log: ${logPath}`);
}
