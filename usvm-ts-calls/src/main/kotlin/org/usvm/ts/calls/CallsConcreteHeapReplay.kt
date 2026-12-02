package org.usvm.ts.calls

/** Used inside the existing native replay wrapper with its lossless primitive decoder and exact prototype registry. */
internal fun callsConcreteHeapRestoreSource(): String = """
    function restoreCallsConcreteHeap(graph: any, prototypes: Map<string, object>, decodePrimitive: (x: any) => any,
                                     writeBinding?: (field: any, value: any) => void): any {
      const objects = new Map<number, any>();
      for (const node of graph.objects) {
        if (objects.has(node.id)) throw Error('Duplicate concrete object ID');
        let value: any;
        if (node.elements != null) {
          value = new Array(node.elements.length);
        } else {
          const prototype = node.classSignature == null ? Object.prototype : prototypes.get(node.classSignature);
          if (prototype == null) throw Error('Exact concrete class prototype is unavailable: ' + node.classSignature);
          value = Object.create(prototype);
        }
        objects.set(node.id, value);
      }
      function resolve(slot: any): any {
        if (slot.objectId != null) {
          if (!objects.has(slot.objectId)) throw Error('Missing concrete object reference');
          return objects.get(slot.objectId);
        }
        return decodePrimitive(slot.primitive);
      }
      for (const node of graph.objects) {
        const target = objects.get(node.id);
        const entries = node.elements != null
          ? node.elements.map((value: any, index: number) => [String(index), value])
          : Object.entries(node.fields);
        for (const [key, value] of entries) {
          if (node.elements != null && value === null) continue; // Keep the preallocated slot absent.
          Object.defineProperty(target, key, { value: resolve(value), writable: true, enumerable: true, configurable: true });
        }
      }
      for (const field of graph.environmentFields ?? []) {
        if (writeBinding == null) throw Error('Initial environment binding setter is unavailable');
        writeBinding(field, resolve(field.value));
      }
      return { receiver: graph.receiver == null ? undefined : resolve(graph.receiver),
               arguments: graph.arguments.map(resolve), objects, resolve };
    }
""".trimIndent()

internal fun callsInputMethodDoubleSource(): String = """
    function installCallsInputMethodDouble(calls: any[], restored: any) {
      let consumed = 0;
      let mismatch: string | undefined;

      function invoke(owner: object, receiver: object, name: string, args: unknown[]): unknown {
        const next = calls[consumed];
        const matches = next && Object.is(owner, receiver) && Object.is(receiver, restored.objects.get(next.receiverObjectId)) &&
          name === next.methodName && args.length === next.arguments.length &&
          args.every((arg, index) => Object.is(arg, restored.resolve(next.arguments[index])));
        if (!matches) {
          mismatch ??= 'Unexpected generated input method call ' + name + ' at index ' + consumed;
          throw new Error(mismatch);
        }

        consumed++;
        return restored.resolve(next.returnedValue);
      }

      const installed = new Map<object, Set<string>>();
      for (const call of calls) {
        const receiver = restored.objects.get(call.receiverObjectId);
        const name = call.methodName;
        let names = installed.get(receiver);
        if (names?.has(name)) continue;
        if (receiver == null || Object.getPrototypeOf(receiver) !== Object.prototype || Reflect.has(receiver, name)) {
          throw new Error('Cannot install generated input method ' + name + ' on an existing member or prototype');
        }
        if (names === undefined) {
          names = new Set<string>();
          installed.set(receiver, names);
        }
        names.add(name);
        Object.defineProperty(receiver, name, {
          value: function (this: object, ...args: unknown[]) { return invoke(receiver, this, name, args); },
          writable: true,
          configurable: true,
        });
      }
      return () => {
        const inputTranscriptDiagnostic = mismatch ?? (consumed === calls.length ? undefined :
          'Generated input method transcript stopped at index ' + consumed + ' of ' + calls.length);
        return { consumedInputMethodCalls: consumed, inputTranscriptDiagnostic,
                 inputTranscriptMatched: inputTranscriptDiagnostic === undefined };
      };
    }
""".trimIndent()
