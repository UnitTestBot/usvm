class ConstructorBase {
    readonly nameSeenDuringInitialization = this.constructor.name;
}

class ConstructorLeaf extends ConstructorBase {
    constructor() {
        super();
    }
}

export class ProjectConstructorReflection {
    static actualClassAfterBaseInitialization(): boolean {
        const object: ConstructorBase = new ConstructorLeaf();
        const constructor = object.constructor;
        return constructor === ConstructorLeaf &&
            constructor.name === "ConstructorLeaf" &&
            object.nameSeenDuringInitialization === "ConstructorLeaf";
    }

    static ownConstructorIsUsed(): boolean {
        const object: any = new ConstructorLeaf();
        object.constructor = { name: "Own" };
        return object.constructor.name === "Own";
    }

    static structuralInput(object: ConstructorBase): string {
        return object.constructor.name;
    }

    static assignConstructor(): string {
        const object = new ConstructorLeaf();
        Object.assign(object, { constructor: { name: "Changed" } });

        return object.constructor.name;
    }

    static afterPrototypeMutation(): string {
        const object: any = new ConstructorLeaf();
        Object.setPrototypeOf(object, { constructor: { name: "Changed" } });
        return object.constructor.name;
    }
}
