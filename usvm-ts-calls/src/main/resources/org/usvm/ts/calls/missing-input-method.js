function examineStructuralInput(candidate, restored) {
  const decision = { status: 'NO_MISSING_METHOD_RULE', installed: false, calls: 0, ownerCalls: 0 };
  const fields = candidate.structural?.fields;
  if (fields == null) return decision;
  if (candidate.invocationKind !== 'INSTANCE_METHOD') {
    decision.status = 'ENTRY_HAS_NO_INPUT_RECEIVER';
    return decision;
  }

  const validPath = Array.isArray(fields) && fields.length > 0 && fields.every(name =>
    typeof name === 'string' && /^[A-Za-z_$][A-Za-z0-9_$]*$/.test(name));
  if (!validPath) {
    decision.status = 'UNSUPPORTED_METHOD_PATH';
    return decision;
  }

  const byId = new Map(candidate.inputs.objects.map(node => [node.id, node]));
  let slot = candidate.inputs.receiver;
  let value = restored.receiver;
  for (const key of fields.slice(0, -1)) {
    const node = byId.get(slot?.objectId);
    if (!node || !node.fields || !Object.hasOwn(node.fields, key)) {
      decision.status = 'PATH_NOT_OWN_GRAPH_REFERENCE';
      return decision;
    }

    const descriptor = Object.getOwnPropertyDescriptor(value, key);
    slot = node.fields[key];
    const next = restored.objects.get(slot.objectId);
    if (!next || !descriptor || !Object.hasOwn(descriptor, 'value') || descriptor.value !== next) {
      decision.status = 'PATH_NOT_OWN_GRAPH_REFERENCE';
      return decision;
    }
    value = next;
  }

  const owner = byId.get(slot?.objectId);
  if (!owner) {
    decision.status = 'OWNER_NOT_GRAPH_OBJECT';
    return decision;
  }

  if (value !== restored.objects.get(owner.id) || owner.elements != null || owner.classSignature != null ||
      owner.classSourceFile != null || owner.className != null || Object.getPrototypeOf(value) !== Object.prototype) {
    decision.status = 'OWNER_NOT_ORDINARY_PLAIN_OBJECT';
    return decision;
  }

  const method = fields.at(-1);
  if (Reflect.has(value, method)) {
    decision.status = 'METHOD_ALREADY_PRESENT';
    return decision;
  }
  if (!Object.isExtensible(value)) {
    decision.status = 'OWNER_NOT_EXTENSIBLE';
    return decision;
  }

  decision.status = 'ELIGIBLE';
  decision.ownerId = owner.id;
  decision.method = method;
  if (candidate.structural.install) {
    Object.defineProperty(value, method, {
      value: function () {
        decision.calls++;
        if (this === value) decision.ownerCalls++;
        return undefined;
      },
      writable: true,
      enumerable: true,
      configurable: true,
    });
    decision.installed = true;
  }
  return decision;
}

async function observeMissingInputMethod(candidate, restored, invoke, encode, isPromise) {
  const decision = examineStructuralInput(candidate, restored);
  if (candidate.structural.install && !decision.installed) {
    return {
      completion: 'NOT_INVOKED', returnValue: '', returnValueRepresentable: false, diagnostic: '',
      missingMethod: JSON.stringify({
        atCompletion: decision, afterDrain: decision, typeError: false, returnedPromise: false,
        unhandledRejections: [],
      }),
    };
  }

  const rejections = new Map();
  function onRejection(reason, promise) {
    let errorType = typeof reason;
    let message = '';
    try {
      if (reason instanceof Error) errorType = reason.name;
      message = (reason instanceof Error ? reason.message : String(reason)).slice(0, 1000);
    } catch {
      errorType = 'UNREADABLE';
    }
    rejections.set(promise, { errorType, message, handledWithinWindow: false });
  }
  function onHandled(promise) {
    const report = rejections.get(promise);
    if (report) report.handledWithinWindow = true;
  }

  process.on('unhandledRejection', onRejection);
  process.on('rejectionHandled', onHandled);
  try {
    let completion = 'RETURNED';
    let diagnostic = '';
    let typeError = false;
    let returnedPromise = false;
    let value;
    try {
      value = invoke();
      returnedPromise = isPromise(value);
    } catch (error) {
      completion = 'THREW';
      typeError = error instanceof TypeError;
      diagnostic = error instanceof Error ? error.name + ': ' + error.message : 'Thrown ' + typeof error;
    }
    const atCompletion = { ...decision };

    let returnValue = '';
    let returnValueRepresentable = false;
    if (completion === 'RETURNED' && !returnedPromise) {
      try {
        returnValue = JSON.stringify(encode(value));
        returnValueRepresentable = true;
      } catch (error) {
        diagnostic = error instanceof Error ? error.message : 'Unrepresentable return value';
      }
    }

    await Promise.resolve();
    await new Promise(resolve => setImmediate(resolve));
    await new Promise(resolve => setImmediate(resolve));

    return {
      completion, returnValue, returnValueRepresentable, diagnostic,
      missingMethod: JSON.stringify({
        atCompletion, afterDrain: decision, typeError, returnedPromise, unhandledRejections: [...rejections.values()],
      }),
    };
  } finally {
    process.off('unhandledRejection', onRejection);
    process.off('rejectionHandled', onHandled);
  }
}
