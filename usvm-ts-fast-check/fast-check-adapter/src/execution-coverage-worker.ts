import { Session, type Debugger, type Profiler } from 'node:inspector';
import { parentPort, workerData } from 'node:worker_threads';
import { mergeProcessCovs } from '@bcoe/v8-coverage';
import type { AdmittedStatementLines } from './admitted-statement-lines.js';

export interface ExecutionCoverageSnapshot {
  kind: 'coverage';
  admittedInvocations: number;
  result: Profiler.ScriptCoverage[];
  statementLines: AdmittedStatementLines[];
  scripts: Record<string, { lineLengths: number[]; sourceMapUrl?: string }>;
}

// The statement pass is supplementary and runs before c8 publishes its report.
// Bound the amount of generated source and inline map it can parse per run.
const MAX_STATEMENT_MAP_CHARACTERS = 256 * 1024;

const port = parentPort;
if (port === null) throw new Error('Coverage collector requires a worker');

const session = new Session();
const parsedScripts = new Map<string, Debugger.ScriptParsedEventDataType>();
const scriptIds = new Map<string, string>();
session.connectToMainThread();
session.on('Debugger.scriptParsed', ({ params }) => parsedScripts.set(params.scriptId, params));

// Keep the port referenced while inspector replies are pending. A one-shot
// listener would let this worker exit before an asynchronous snapshot finishes.
let admitted: Profiler.ScriptCoverage[] = [];
let admittedInvocations = 0;

const completion = new Int32Array(workerData.completion);
port.on('message', (command: 'reset' | 'admit' | 'take') => {
  void takeSnapshot(command).then(snapshot => {
    if (command === 'take') port.postMessage(snapshot);
    else {
      Atomics.store(completion, 0, 1);
      Atomics.notify(completion, 0);
    }
  }).catch(error => {
    Atomics.store(completion, 0, -1);
    Atomics.notify(completion, 0);
    throw error;
  });
});

await post('Profiler.enable');
await post('Debugger.enable');
await post('Profiler.startPreciseCoverage', { callCount: true, detailed: true });

port.postMessage('ready');

async function takeSnapshot(command: 'reset' | 'admit' | 'take'): Promise<ExecutionCoverageSnapshot> {
  const coverage = await post<Profiler.TakePreciseCoverageReturnType>('Profiler.takePreciseCoverage');
  for (const script of coverage.result) scriptIds.set(script.url, script.scriptId);
  if (command === 'admit') {
    admitted = mergeProcessCovs([{ result: admitted }, { result: coverage.result }]).result;
    admittedInvocations += 1;
  }
  const result = command === 'take' && workerData.admittedOnly === true ? admitted : coverage.result;
  const scripts: ExecutionCoverageSnapshot['scripts'] = Object.create(null);
  const statementLines: AdmittedStatementLines[] = [];
  let statementCharactersRemaining = MAX_STATEMENT_MAP_CHARACTERS;
  for (const script of command === 'take' ? result : []) {
    if (!script.url.startsWith('file:')) continue;

    const { scriptSource } = await post<Debugger.GetScriptSourceReturnType>(
      'Debugger.getScriptSource', { scriptId: scriptIds.get(script.url) ?? script.scriptId },
    );
    const sourceMapUrl = parsedScripts.get(scriptIds.get(script.url) ?? script.scriptId)?.sourceMapURL;
    // Work from the actual generated script in the passive isolate, before c8
    // turns the report into a line map and before the separate branch converter.
    const isTypeScript = /\.(?:ts|tsx|mts|cts)$/u.test(script.url);
    const statementCharacters = scriptSource.length + (sourceMapUrl?.length ?? 0);
    const fitsStatementBudget = statementCharacters <= statementCharactersRemaining;
    if (workerData.admittedOnly === true && isTypeScript && fitsStatementBudget) {
      statementCharactersRemaining -= statementCharacters;
      const { admittedStatementLines } = await import('./admitted-statement-lines.js');
      const evidence = admittedStatementLines(script, scriptSource, sourceMapUrl);
      if (evidence !== undefined) statementLines.push(evidence);
    }

    scripts[script.url] = {
      // V8 offsets are UTF-16 offsets. Keep CR in a CRLF line, like Node's cache.
      lineLengths: scriptSource.split(/[\n\u2028\u2029]/).map(line => line.length),
      ...(sourceMapUrl === undefined || sourceMapUrl.length === 0 ? {} : { sourceMapUrl }),
    };
  }

  if (command === 'take') {
    await post('Profiler.stopPreciseCoverage');
    session.disconnect();
  }

  return { kind: 'coverage', result, scripts, admittedInvocations, statementLines };
}

function post<T = unknown>(method: string, params: object = {}): Promise<T> {
  return new Promise<T>((resolve, reject) => {
    session.post(method, params, (error, result) => {
      if (error !== null) reject(error);
      else resolve(result as T);
    });
  });
}
