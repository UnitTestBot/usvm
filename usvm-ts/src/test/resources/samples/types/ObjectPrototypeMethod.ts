class ObjectPrototypeMethod {
    captured(): boolean {
        const first = Object.prototype.hasOwnProperty;
        const second = Object.prototype.hasOwnProperty;

        return typeof first === "function" && first === second;
    }

    shadowed(): boolean {
        const Object = { prototype: { hasOwnProperty: 42 } };

        return Object.prototype.hasOwnProperty === 42;
    }

    detachedCall(): boolean {
        const fn = Object.prototype.hasOwnProperty;

        return fn("key");
    }

    mutated(): void {
        Object.prototype.hasOwnProperty = () => false;
    }

    escaped(): object {
        return Object.prototype;
    }

    arrayPrototype(): unknown {
        return Array.prototype.hasOwnProperty;
    }
}
