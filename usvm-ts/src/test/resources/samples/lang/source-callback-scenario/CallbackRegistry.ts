export class CallbackRegistry {
  private listener: (value: number) => void = () => {};

  addListener(listener: (value: number) => void): void {
    this.listener = listener;
  }

  emit(value: number): void {
    const listener = this.listener;
    listener(value);
  }
}
