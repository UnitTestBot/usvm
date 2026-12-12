class ObjectResidualMutation {
    static hiddenProperty(): boolean {
        const target = { x: 1 };
        Object.defineProperty(target, "x", { enumerable: false });

        const copy = { ...target };
        return !("x" in copy);
    }

    static assignedProperty(): boolean {
        const target = { x: 1 };
        Object.assign(target, { x: 2 });

        const copy = { ...target };
        return copy.x === 2;
    }

    static aliasAndBoxedTarget(): boolean {
        const target = { x: 1 };
        const aliases: any[] = [target];
        const assign = Object.assign;
        assign(aliases[0], { x: 2 });

        const copy = { ...target };
        return copy.x === 2;
    }

    static extractedDefinition(): boolean {
        const target = { x: 1 };
        const define = Object.defineProperty;
        define(target, "x", { get: () => 3 });

        const copy = { ...target };
        return copy.x === 3;
    }

    static changedPrototype(): boolean {
        const target = { x: 1 };
        Object.setPrototypeOf(target, { y: 2 });

        const copy = { ...target };
        return copy.x === 1 && !("y" in copy);
    }

    static keysAfterDefinition(): boolean {
        const target = { x: 1 };
        Object.defineProperties(target, { x: { enumerable: false } });
        return Object.keys(target).length === 0;
    }

    static valuesAfterAssignment(): boolean {
        const target = { x: 1 };
        Object.assign(target, { x: 2 });
        return Object.values(target)[0] === 2;
    }

    static entriesAfterAssignment(): boolean {
        const target = { x: 1 };
        Object.assign(target, { y: 2 });
        return Object.entries(target).length === 2;
    }

    static hasOwnAfterDefinition(): boolean {
        const target = {};
        Object.defineProperty(target, "x", { value: 1 });
        return Object.hasOwn(target, "x");
    }

    static unaffectedSource(): boolean {
        const target = { x: 1 };
        const source = { x: 2 };
        Object.assign(target, source);

        const copy = { ...source };
        return copy.x === 2 && Object.values(source)[0] === 2;
    }

    static shadowedObject(): boolean {
        const Object = new ProjectObject();
        const target = { x: 1 };
        Object.defineProperty(target);

        const copy = { ...target };
        return copy.x === 3;
    }
}

class ProjectObject {
    defineProperty(target: { x: number }): void {
        target.x = 3;
    }
}
