'use strict';

const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const fs = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');
const { types } = require('node:util');
const vm = require('node:vm');

const sourcePath = path.join(__dirname, '../src/main/resources/org/usvm/ts/calls/missing-input-method.js');
const source = fs.readFileSync(sourcePath, 'utf8');
const { examineStructuralInput, observeMissingInputMethod } = vm.runInThisContext(
  source + '\n({ examineStructuralInput, observeMissingInputMethod });',
);

function fixture() {
  class Fixture {
    invoke() {
      assert.equal(this.service, this.alias);
      assert.equal(0 in this.values, false);
      assert.equal(1 in this.values, true);
      return this.service.missing();
    }
  }
  const owner = {};
  const values = [, undefined];
  const receiver = Object.assign(Object.create(Fixture.prototype), { service: owner, alias: owner, values });
  const objects = new Map([[0, receiver], [1, owner], [2, values]]);
  const graph = {
    receiver: { objectId: 0 },
    objects: [
      {
        id: 0, className: 'Fixture', classSignature: 'Fixture', classSourceFile: 'fixture.ts',
        fields: { service: { objectId: 1 }, alias: { objectId: 1 }, values: { objectId: 2 } },
      },
      { id: 1, fields: {} },
      { id: 2, elements: [null, { primitive: { kind: 'undefined' } }] },
    ],
  };
  return { candidate: { invocationKind: 'INSTANCE_METHOD', inputs: graph }, owner, restored: { receiver, objects } };
}

test('one own method on the same object, with independent original and alternative runs', async () => {
  const original = fixture();
  const alternative = fixture();
  const originalGraph = structuredClone(original.candidate.inputs);
  const encode = value => ({ kind: typeof value });
  original.candidate.structural = { fields: ['service', 'missing'], install: false };
  alternative.candidate.structural = { fields: ['service', 'missing'], install: true };

  const before = await observeMissingInputMethod(
    original.candidate, original.restored, () => original.restored.receiver.invoke(), encode, types.isPromise,
  );
  const after = await observeMissingInputMethod(
    alternative.candidate, alternative.restored, () => alternative.restored.receiver.invoke(), encode, types.isPromise,
  );
  const trace = JSON.parse(after.missingMethod);

  assert.equal(before.completion, 'THREW');
  assert.equal(JSON.parse(before.missingMethod).typeError, true);
  assert.equal(after.completion, 'RETURNED');
  assert.equal(after.returnValue, '{"kind":"undefined"}');
  assert.deepEqual(trace.atCompletion, {
    status: 'ELIGIBLE', installed: true, calls: 1, ownerCalls: 1, ownerId: 1, method: 'missing',
  });
  assert.deepEqual(trace.unhandledRejections, []);
  assert.deepEqual(Object.keys(alternative.owner), ['missing']);
  assert.deepEqual(Object.keys(original.owner), []);
  assert.equal(Object.getPrototypeOf(alternative.owner), Object.prototype);
  assert.deepEqual(alternative.candidate.inputs, originalGraph);
});

test('guard refuses existing methods, prototype roots, accessors and primitive owners', () => {
  const cases = [
    ['own non-callable', f => { f.owner.missing = undefined; }, 'METHOD_ALREADY_PRESENT'],
    ['own accessor', f => {
      Object.defineProperty(f.owner, 'missing', { get() { throw Error('must not run'); } });
    }, 'METHOD_ALREADY_PRESENT'],
    ['inherited name', f => { f.candidate.structural.fields[1] = 'toString'; }, 'METHOD_ALREADY_PRESENT'],
    ['missing link', f => { f.candidate.structural.fields[0] = 'unrecorded'; }, 'PATH_NOT_OWN_GRAPH_REFERENCE'],
    ['intermediate accessor', f => {
      Object.defineProperty(f.restored.receiver, 'service', { get() { throw Error('must not run'); } });
    }, 'PATH_NOT_OWN_GRAPH_REFERENCE'],
    ['array owner', f => { f.candidate.structural.fields[0] = 'values'; }, 'OWNER_NOT_ORDINARY_PLAIN_OBJECT'],
    ['custom prototype', f => { Object.setPrototypeOf(f.owner, {}); }, 'OWNER_NOT_ORDINARY_PLAIN_OBJECT'],
    ['class-tagged owner', f => { f.candidate.inputs.objects[1].className = 'Custom'; }, 'OWNER_NOT_ORDINARY_PLAIN_OBJECT'],
    ['unqualified path token', f => { f.candidate.structural.fields[1] = 'a.b'; }, 'UNSUPPORTED_METHOD_PATH'],
    ['non-extensible owner', f => { Object.freeze(f.owner); }, 'OWNER_NOT_EXTENSIBLE'],
    ['primitive link', f => {
      f.candidate.inputs.objects[0].fields.service = { primitive: { kind: 'boolean', value: false } };
      f.restored.receiver.service = false;
    }, 'PATH_NOT_OWN_GRAPH_REFERENCE'],
  ];
  for (const [name, prepare, status] of cases) {
    const f = fixture();
    f.candidate.structural = { fields: ['service', 'missing'], install: true };
    prepare(f);

    const result = examineStructuralInput(f.candidate, f.restored);

    assert.equal(result.status, status, name);
    assert.equal(result.installed, false, name);
  }
});

test('separates a return from a later unhandled rejection in the native process', () => {
  const script = source + `
    const candidate = {
      invocationKind: 'INSTANCE_METHOD',
      structural: { fields: ['missing'], install: true },
      inputs: { receiver: { objectId: 0 }, objects: [{ id: 0, fields: {} }] },
    };
    const receiver = {};
    const restored = { receiver, objects: new Map([[0, receiver]]) };
    observeMissingInputMethod(candidate, restored, () => {
      receiver.missing();
      Promise.reject(new Error('later'));
      return 7;
    }, value => value, require('node:util').types.isPromise).then(result => {
      process.stdout.write(JSON.stringify(result));
    });
  `;

  const result = JSON.parse(execFileSync(process.execPath, ['--unhandled-rejections=throw', '-e', script], {
    encoding: 'utf8', timeout: 10000,
  }));
  const trace = JSON.parse(result.missingMethod);

  assert.equal(result.completion, 'RETURNED');
  assert.equal(trace.atCompletion.ownerCalls, 1);
  assert.deepEqual(trace.unhandledRejections, [{ errorType: 'Error', message: 'later', handledWithinWindow: false }]);
});
