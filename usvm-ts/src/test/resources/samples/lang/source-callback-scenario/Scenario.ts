import { CallbackRegistry } from "./CallbackRegistry";

class Counter {
  total = 0;
}

export function withSourceCallback(repeat: boolean): number {
  const registry = new CallbackRegistry();
  const counter = new Counter();
  const listener = (value: number): void => {
    counter.total += value;
  };

  registry.addListener(listener);
  registry.emit(2);
  if (repeat) {
    registry.emit(3);
  }

  return counter.total;
}
